"""Validate Docker --env-file input without printing values or contacting services."""
from __future__ import annotations

import base64
import binascii
import ipaddress
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit


REQUIRED = (
    "DB_URL DB_USERNAME DB_PASSWORD JWT_SECRET_KEY GOOGLE_CLIENT_ID GEMINI_API_KEY "
    "GOOGLE_PROXY_URL FRONTEND_URL AI_SERVER_URL AI_SERVER_API_KEY LL_INTERNAL_SERVER_URL "
    "LL_INTERNAL_JWT_SECRET_BASE64 CHAT_GATEWAY_BASE_URL "
    "CHAT_RUNTIME_ENVIRONMENT CHAT_GATEWAY_SECRET_BASE64 "
    "CHAT_CORE_IDENTITY_SECRET_BASE64 CLOUDFLARE_R2_BUCKET CLOUDFLARE_R2_ACCESS_KEY_ID "
    "CLOUDFLARE_R2_SECRET_ACCESS_KEY CLOUDFLARE_R2_ENDPOINT CLOUDFLARE_R2_REGION "
    "CLOUDFLARE_R2_PUBLIC_BASE_URL NOVEL_AI_SERVER_API_KEY NOVEL_AUDIO_SPOOL_DIR"
).split()
EXPECTED = {
    "AI_SERVER_URL": "https://161.33.34.50:8443",
    "LL_INTERNAL_SERVER_URL": "https://150.230.61.24:8443",
    "CHAT_GATEWAY_BASE_URL": "https://217.142.244.88:8443",
    "CHAT_RUNTIME_ENVIRONMENT": "Production",
    "FRONTEND_URL": "https://translacat.vercel.app",
    "NOVEL_AUDIO_SPOOL_DIR": "/app/data/novel-audio-spool",
}
RETIRED_AVAILABILITY_KEYS = (
    "NOVEL_READER_ENABLED", "NOVEL_AI_ENABLED", "NOVEL_GATEWAY_ENABLED",
    "CHAT_GATEWAY_ENABLED", "CHAT_CORE_IDENTITY_ENABLED",
    "LANGUAGE_LEARNING_REMOTE_ENABLED", "LANGUAGE_LEARNING_GROWTH_ENABLED",
    "TRANSLACAT_VOICE_ENABLED",
)


# 정규 HTTPS origin 문자열이면 True를 돌려준다. 포트·호스트 파싱이나 정규 형식이 맞지 않으면 False다.
def canonical_https_origin(raw: str) -> bool:
    # 패턴·인증·경로를 받지 않는다. 브라우저가 보내는 소문자 host와 정규 port/IP 표기만 허용한다.
    if not raw or not raw.isascii() or any(ord(char) <= 32 or ord(char) >= 127 for char in raw):
        return False
    if '*' in raw or '%' in raw:
        return False
    try:
        parsed = urlsplit(raw)
        host, port = parsed.hostname, parsed.port
        if parsed.scheme != 'https' or not host or parsed.username is not None or parsed.password is not None:
            return False
        if parsed.path or parsed.query or parsed.fragment or port == 443 or port == 0:
            return False

        try:
            address = ipaddress.ip_address(host)
            canonical_host = '[' + str(address) + ']' if address.version == 6 else str(address)
        except ValueError:
            labels = host.split('.')
            if len(host) > 253 or len(labels) < 2 or labels[-1].isdigit() or re.fullmatch(r'0x[0-9a-f]+', labels[-1]):
                return False
            if any(re.fullmatch(r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?', label) is None for label in labels):
                return False
            canonical_host = host

        # IP 또는 DNS 형식이 확정되면 원래 문자열과 비교해 이미 정규 표기인지 판단한다.
        expected = 'https://' + canonical_host + (':' + str(port) if port is not None else '')
        return raw == expected
    except ValueError:
        return False


def valid_cors_allowed_origins(raw: str, frontend: str) -> bool:
    # 선택 override도 기존 FE origin을 포함해야 한다. 정확한 두 origin까지 허용하며 wildcard로 넓히지 않는다.
    origins = raw.split(',')
    return (1 <= len(origins) <= 2 and len(set(origins)) == len(origins)
            and frontend in origins and all(canonical_https_origin(origin) for origin in origins))


# 선택 푸시 설정의 조합과 값 범위를 검사한다. 허용하면 None, 거절하면 값을 포함하지 않는 코드다.
def push_settings_error(values: dict[str, str]) -> str | None:
    # 공개 푸시 설정은 완전체 또는 명시 OFF만 받는다. 값을 trim하거나 다른 환경을 추정하지 않는다.
    enabled = 'PUSH_INSTALLATIONS_ENABLED'
    maximum = 'PUSH_INSTALLATIONS_MAXIMUMACTIVEPERUSER'
    project = 'PUSH_INSTALLATIONS_ALLOWEDPROJECTS_DEVELOPMENT_0'
    names = (enabled, maximum, project)
    present = set(names).intersection(values)
    if not present:
        return None
    if enabled not in present:
        return 'PUSH_PARTIAL_CONFIGURATION'
    if values[enabled] not in ('true', 'false'):
        return 'PUSH_INVALID_ENABLED'
    if values[enabled] == 'false' and present == {enabled}:
        return None
    if present != set(names):
        return 'PUSH_PARTIAL_CONFIGURATION'

    # 완전체가 확인된 뒤에만 숫자·프로젝트 ID를 읽어 누락 오류와 형식 오류를 구분한다.
    if re.fullmatch(r'[1-9]|10', values[maximum]) is None:
        return 'PUSH_INVALID_MAXIMUM'
    if re.fullmatch(r'[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}', values[project]) is None:
        return 'PUSH_INVALID_PROJECT'
    return None


# Docker env-file 원본 바이트의 형식과 운영 설정 계약을 검사한다. 발견한 오류는 키·줄 번호·고정 문구로 반환한다.
def validate(raw: bytes) -> list[str]:
    errors: list[str] = []

    # Docker는 값의 인용부호/$/추가 '='를 해석하지 않는다. 값을 임의로 strip하지 않는다.
    if raw.startswith(b"\xef\xbb\xbf"):
        errors.append("FILE: UTF-8 BOM is not allowed")
    if b"\r" in raw or b"\0" in raw:
        errors.append("FILE: use LF without NUL bytes")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        return errors + ["FILE: UTF-8 decoding failed"]

    # UTF-8 디코딩에 성공한 경우에만 행을 읽고 필수 계약에 쓰는 키와 원래 값을 분리한다.
    values: dict[str, str] = {}
    for number, line in enumerate(text.split('\n'), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, separator, value = line.partition("=")
        if not separator or not re.fullmatch(r"[A-Z][A-Z0-9_]*", key):
            errors.append(f"LINE {number}: invalid KEY=value record")
            continue
        if key in values:
            errors.append(f"{key}: duplicate key")
        values[key] = value

    # 선택 공개 푸시 설정도 workflow와 같은 완전체/OFF 계약으로 검사한다.
    push_error = push_settings_error(values)
    if push_error:
        errors.append('PUSH_INSTALLATIONS: ' + push_error)

    # 현재 prod profile의 필수 계약을 검사하되 credential 값은 어느 오류에도 넣지 않는다.
    for key in REQUIRED:
        value = values.get(key, "")
        if not value.strip():
            errors.append(f"{key}: missing or empty")
        elif re.search(r"(?i)(?:change[_-]?me|replace[_-]?me|placeholder|<[^>]+>|\$\{)", value):
            errors.append(f"{key}: unresolved placeholder")
    for key, expected in EXPECTED.items():
        if values.get(key) != expected:
            errors.append(f"{key}: production contract mismatch")
    for key in RETIRED_AVAILABILITY_KEYS:
        if key in values:
            errors.append(f"{key}: retired service availability setting must be removed")

    # 미설정은 기존 FRONTEND_URL 단일 origin을 유지한다. 명시한 빈 값이나 넓은 패턴은 배포 전에 거부한다.
    if 'CORS_ALLOWED_ORIGINS' in values and not valid_cors_allowed_origins(values['CORS_ALLOWED_ORIGINS'], values.get('FRONTEND_URL', '')):
        errors.append('CORS_ALLOWED_ORIGINS: requires one or two unique canonical HTTPS origins including FRONTEND_URL')

    # 소설 전용 인증은 필수이며 기존 공통 AI 소비자의 키로 대체하지 않는다.
    novel_key = values.get("NOVEL_AI_SERVER_API_KEY", "")
    if len(novel_key.encode("utf-8")) < 32:
        errors.append("NOVEL_AI_SERVER_API_KEY: requires at least 32 bytes")
    if novel_key and novel_key == values.get("AI_SERVER_API_KEY"):
        errors.append("NOVEL_AI_SERVER_API_KEY: must differ from the shared AI key")
    for key in ("JWT_SECRET_KEY", "LL_INTERNAL_JWT_SECRET_BASE64", "CHAT_GATEWAY_SECRET_BASE64", "CHAT_CORE_IDENTITY_SECRET_BASE64"):
        try:
            decoded = base64.b64decode(values.get(key, ""), validate=True)
            if len(decoded) < 32:
                errors.append(f"{key}: requires at least 256 bits")
        except (binascii.Error, ValueError):
            errors.append(f"{key}: invalid Base64")

    # URL query는 application-prod.properties가 붙인다. Core DB 이전/로컬 설정 혼입을 차단한다.
    db = values.get("DB_URL", "")
    if not re.fullmatch(r"jdbc:(?:log4jdbc:)?mysql://[a-zA-Z0-9.-]+\.tidbcloud\.com:4000/translacat", db):
        errors.append("DB_URL: expected the existing TiDB Core URL without a query")
    for key in ("GOOGLE_PROXY_URL", "CLOUDFLARE_R2_ENDPOINT", "CLOUDFLARE_R2_PUBLIC_BASE_URL"):
        try:
            parsed = urlsplit(values.get(key, ""))
        except ValueError:
            errors.append(f"{key}: invalid URL")
            continue
        if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password:
            errors.append(f"{key}: expected an HTTPS URL without userinfo")
        elif parsed.hostname in ("localhost", "127.0.0.1", "::1", "host.docker.internal"):
            errors.append(f"{key}: local host is forbidden")
    return errors


# 지정한 env 파일의 유효성을 출력한다. 형식 오류는 코드 2로 종료하고 설정 원문은 출력하지 않는다.
def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("Usage: python3 scripts/validate-release-env.py ENV_FILE")
    try:
        errors = validate(Path(sys.argv[1]).read_bytes())
    except OSError:
        raise SystemExit("Environment file cannot be read") from None

    # 검사는 파일을 읽고 난 뒤 실행하며 사용자에게는 실패 구분과 오류 문구만 전달한다.
    if errors:
        print("\n".join(errors), file=sys.stderr)
        raise SystemExit(2)
    print("Production env validation PASS (values are not printed)")


if __name__ == "__main__":
    main()
