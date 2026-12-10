"""Failure-injection tests; every Docker/Git/HTTP/lock operation is fake.
Run: python scripts/check_deploy_release.py
Only synthetic credentials/dictionary fixtures are used; no production env is read.
"""
from __future__ import annotations

import base64
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts" / "deploy-release.sh"
VALIDATOR = ROOT / "scripts" / "validate-release-env.py"
NAME = re.search(r'^CONTAINER="([^"]+)"', SCRIPT.read_text(encoding="utf-8"), re.MULTILINE).group(1)
SHA = "1" * 40
FAKE = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
name = Path(sys.argv[0]).name
args = sys.argv[1:]
state_path = Path(os.environ["PROBE_STATE"])
state = json.loads(state_path.read_text())
fault = os.environ["PROBE_FAULT"]
container = os.environ["PROBE_CONTAINER"]
sha = os.environ["PROBE_SHA"]
with open(os.environ["PROBE_CALLS"], "a") as out:
    out.write(json.dumps([name, *args]) + "\n")

def end(code=0, output=""):
    state_path.write_text(json.dumps(state))
    if output: print(output)
    sys.exit(code)
if name == "git":
    if args[0] == "diff": end(1 if fault == "dirty" else 0)
    if "--error-unmatch" in args: end(0 if fault == "tracked_env" else 1)
    if "--others" in args:
        if fault == "worktree_list": end(15)
        paths = ["unexpected.txt"] if fault == "untracked" else [".env", "sudachi/system_full.dic"]
        if fault == "dictionary": paths = [".env"]
        sys.stdout.write("\0".join(paths) + "\0")
        end()
    end(0, "0" * 40 if fault == "checkout" else sha)
if name == "sleep": end()
if name == "flock": end(1 if fault == "lock" else 0)
if name == "curl":
    new = state.get(container, {}).get("sha") == sha
    if new and fault == "transient_health":
        state[container]["health_checks"] = state[container].get("health_checks", 0) + 1
    failed = fault in ("health", "rollback_start", "rollback_rename", "rollback_remove", "rollback_health")
    temporarily_unhealthy = new and fault == "transient_health" and state[container]["health_checks"] <= 2
    code = "503" if (new and failed) or fault == "rollback_health" or temporarily_unhealthy else "200"
    body = {"resultCode": 200, "body": "WRONG" if new and fault == "health_body" else "OK"}
    Path(args[args.index("--output") + 1]).write_text(json.dumps(body))
    end(28 if new and fault == "health_timeout" else 0, code)
if args[:2] == ["network", "inspect"]: end(1)
if args[:2] == ["network", "create"]: end(1 if fault == "network" else 0, "fake-network")
if args[:2] == ["volume", "inspect"]:
    if fault == "volume_foreign": end(0, "unowned" if "--format" in args else "existing-volume")
    end(1)
if args[:2] == ["volume", "create"]: end(17 if fault == "volume" else 0, "fake-owned-volume")
if args[0] == "build": end(124 if fault == "build_timeout" else 7 if fault == "build" else 0)
if args[:2] == ["image", "inspect"]: end(0, "0" * 40 if fault == "image_revision" else sha)
if args[:2] == ["container", "ls"]:
    end(1 if fault == "inspect_unavailable" else 0, "old-id" if container in state else "")
if args[0] == "inspect":
    item = state.get(args[-1])
    if item is None: end(1)
    if "--format" not in args: end()
    fmt = args[args.index("--format") + 1]
    if ".Id" in fmt: end(0, item["id"])
    if "Running" in fmt: end(0, str(item["running"]).lower())
    end(0, "0" * 40 if fault == "revision" else item["sha"])
if args[0] == "stop":
    state[args[-1]]["running"] = False
    end(9 if fault == "stop" else 0)
if args[0] == "rename":
    old, new = args[1:]
    if fault == "rename" and old == container: end(10)
    if fault == "rollback_rename" and old != container: end(10)
    if old not in state or new in state: end(1)
    state[new] = state.pop(old)
    end()
if args[0] == "run":
    if "--rm" in args: end(14 if fault == "image_runtime" else 0)
    if fault == "run": end(11)
    target = args[args.index("--name") + 1]
    records = Path(args[args.index("--env-file") + 1]).read_text().splitlines()
    push_values = dict(line.split("=", 1) for line in records if line.startswith("PUSH_INSTALLATIONS_"))
    state[target] = {"id": "new-id", "running": True, "sha": sha, "env": "new-env", "mount": "new-mount", "push": push_values}
    end(0, "new-container-id")
if args[0] == "logs":
    end(0, "synthetic replacement startup failure")
if args[0] == "start":
    if fault == "rollback_start": end(12)
    state[args[-1]]["running"] = True
    end()
if args[0] == "rm":
    if fault == "rollback_remove": end(13)
    state.pop(args[-1], None)
    end()
end(99, "unsupported probe call: " + repr(args))
'''


def bash_executable() -> str:
    """Use the existing Git Bash on Windows, without installing a runtime."""
    # Windows에서 Git Bash를 먼저 찾아 이후 Cygwin 경로 변환과 같은 런타임을 사용한다.
    if os.name == "nt":
        for candidate in (os.environ.get("GIT_BASH"), r"C:\Program Files\Git\bin\bash.exe", r"C:\Program Files\Git\usr\bin\bash.exe"):
            if candidate and Path(candidate).is_file():
                return candidate
    return shutil.which("bash") or sys.exit("Bash is required; no live deployment is performed.")


def path_for_bash(bash: str, value: Path | str) -> str:
    if os.name != "nt":
        return str(value)
    return subprocess.run([bash, "-lc", 'cygpath -u "$1"', "bash", str(value)],
                          capture_output=True, text=True, check=True).stdout.strip()


def synthetic_environment() -> bytes:
    # 실제 검증기의 필수 키와 계약을 읽어 합성 환경 데이터를 만들고, 승인·거부 규칙을 실행한다.
    spec = importlib.util.spec_from_file_location("release_env", VALIDATOR)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    values = dict.fromkeys(module.REQUIRED, "test-only-value") | module.EXPECTED
    values["NOVEL_AI_SERVER_API_KEY"] = "novel-only-synthetic-authentication-key"
    for key in ("JWT_SECRET_KEY", "LL_INTERNAL_JWT_SECRET_BASE64", "CHAT_GATEWAY_SECRET_BASE64", "CHAT_CORE_IDENTITY_SECRET_BASE64"):
        values[key] = base64.b64encode((key + "x" * 64).encode()[:32]).decode()
    values["DB_URL"] = "jdbc:log4jdbc:mysql://synthetic.tidbcloud.com:4000/translacat"
    for key in ("GOOGLE_PROXY_URL", "CLOUDFLARE_R2_ENDPOINT", "CLOUDFLARE_R2_PUBLIC_BASE_URL"):
        values[key] = "https://synthetic.invalid"
    raw = "".join(f"{key}={value}\n" for key, value in values.items()).encode()
    assert not module.validate(raw)

    # 검증: Docker가 문자 그대로 소비할 특수문자와 잘못된 운영 입력을 구분한다.
    assert not module.validate(raw + b"EXTRA_SECRET=a=$'b\"+/\\\n")
    for invalid in (b"\xef\xbb\xbf" + raw, raw.replace(b"\n", b"\r\n"), raw + b"DB_URL=duplicate\n",
                    raw.replace(b"AI_SERVER_API_KEY=test-only-value", b"AI_SERVER_API_KEY="),
                    raw.replace(b"https://161.33.34.50:8443", b"http://localhost:8000"),
                    raw.replace(b"DB_PASSWORD=test-only-value", b"DB_PASSWORD=CHANGE_ME"),
                    raw.replace(b"JWT_SECRET_KEY=", b"JWT_SECRET_KEY=!")):
        assert module.validate(invalid), "invalid environment was accepted"
    # 검증: 가용성 토글 재도입과 소설 인증의 공유키 fallback을 거부한다.
    for key in module.RETIRED_AVAILABILITY_KEYS:
        assert module.validate(raw + f"{key}=false\n".encode())
    assert module.validate(raw.replace(values["NOVEL_AI_SERVER_API_KEY"].encode(), b"short"))
    assert module.validate(raw.replace(b"AI_SERVER_API_KEY=test-only-value", b"AI_SERVER_API_KEY=" + values["NOVEL_AI_SERVER_API_KEY"].encode()))
    print("PASS environment validator: valid/special characters + 17 invalid fixtures")

    # 준비: 선택 CORS 값이 없어도 기존 FE 계약을 유지하며, 추가할 때도 정확한 두 origin까지만 허용한다.
    frontend = module.EXPECTED['FRONTEND_URL']
    accepted_cors = [frontend, frontend + ',https://native.fixture.invalid',
                     'https://native.fixture.invalid,' + frontend,
                     frontend + ',https://198.51.100.20', frontend + ',https://native.fixture.invalid:8443',
                     frontend + ',https://[2001:db8::20]']
    rejected_cors = ['', ' ', '*', frontend + ',*', 'https://native.fixture.invalid',
                     frontend + ',', ',' + frontend, frontend + ',' + frontend,
                     frontend + ',https://one.fixture.invalid,https://two.fixture.invalid',
                     frontend + ',http://native.fixture.invalid', frontend + ',HTTPS://native.fixture.invalid',
                     frontend + ',https://NATIVE.fixture.invalid', frontend + ',https://native.fixture.invalid.',
                     frontend + ',https://*.fixture.invalid', frontend + ',https://native.fixture.invalid/',
                     frontend + ',https://native.fixture.invalid/path', frontend + ',https://native.fixture.invalid?',
                     frontend + ',https://native.fixture.invalid#', frontend + ',https://user@native.fixture.invalid',
                     frontend + ',https://:password@native.fixture.invalid', frontend + ',https://native.fixture.invalid:443',
                     frontend + ',https://native.fixture.invalid:08443', frontend + ',https://native.fixture.invalid:0',
                     frontend + ',https://native.fixture.invalid:65536', frontend + ',https://native.fixture.invalid:abc',
                     frontend + ',https://native.fixture.invalid ', frontend + ', https://native.fixture.invalid',
                     frontend + ',https://native.fixture.invalid\t', frontend + ',https://native.fixture.invalid\nINJECTED=1',
                     frontend + ',https://native.fixture.invalid\r', frontend + ',https://native.fixture.invalid\x00',
                     frontend + ',https://native.fixture.invalid\u2028', frontend + ',https://한글.fixture.invalid',
                     frontend + ',https://native%2efixture.invalid', frontend + ',https://198.051.100.20',
                     frontend + ',https://0x7f000001', frontend + ',https://[2001:0db8::20]',
                     frontend + ',https://[2001:DB8::20]', frontend + ',https://[fe80::20%25eth0]']

    # 실행 / 검증: 실제 env validator를 사용하며 입력 문자열은 실패 메시지에도 출력하지 않는다.
    for allowed in accepted_cors:
        assert not module.validate(raw + ('CORS_ALLOWED_ORIGINS=' + allowed + '\n').encode()), 'valid CORS override was rejected'
    for rejected in rejected_cors:
        assert not module.valid_cors_allowed_origins(rejected, frontend), 'invalid CORS override was accepted'
        # LF는 env-file 자체의 record 경계다. Secret 값의 LF 차단은 실제 workflow encoder가 검증한다.
        if '\n' in rejected:
            continue
        errors = module.validate(raw + ('CORS_ALLOWED_ORIGINS=' + rejected + '\n').encode())
        assert any(error.startswith('CORS_ALLOWED_ORIGINS:') for error in errors), 'invalid CORS override was accepted'
        assert all(rejected not in error for error in errors if len(rejected) > 8), 'CORS failure disclosed an input value'
    assert module.validate(raw + ('CORS_ALLOWED_ORIGINS=' + frontend + '\nCORS_ALLOWED_ORIGINS=' + frontend + '\n').encode())
    print(f'PASS optional CORS validator: {len(accepted_cors)} accepted + {len(rejected_cors) + 1} rejected fixtures')
    # 공개 푸시 설정은 동일 validator를 거쳐 실제 Docker env-file 소비 경로로 전달한다.
    push_enabled = 'PUSH_INSTALLATIONS_ENABLED'
    push_maximum = 'PUSH_INSTALLATIONS_MAXIMUMACTIVEPERUSER'
    push_project = 'PUSH_INSTALLATIONS_ALLOWEDPROJECTS_DEVELOPMENT_0'
    project_id = '11111111-1111-4111-8111-111111111111'
    valid_push = {push_enabled: 'true', push_maximum: '10', push_project: project_id}
    push_lines = ''.join(key + '=' + value + '\n' for key, value in valid_push.items()).encode()
    for accepted in (b'', (push_enabled + '=false\n').encode(), push_lines,
                     push_lines.replace(b'=true\n', b'=false\n')):
        assert not module.validate(raw + accepted), 'valid push setting was rejected'
    invalid_push = [
        {push_enabled: 'true'}, {push_maximum: '10'}, {push_project: project_id},
        {push_enabled: 'false', push_maximum: '10'}, valid_push | {push_enabled: 'TRUE'},
        valid_push | {push_maximum: '01'}, valid_push | {push_maximum: '0'},
        valid_push | {push_maximum: '11'}, valid_push | {push_maximum: '+1'},
        valid_push | {push_maximum: '1 '}, valid_push | {push_project: project_id + ' '},
        valid_push | {push_project: 'ABCDEFAB-1111-4111-8111-111111111111'},
    ]
    for values in invalid_push:
        addition = ''.join(key + '=' + value + '\n' for key, value in values.items()).encode()
        errors = module.validate(raw + addition)
        assert any(error.startswith('PUSH_INSTALLATIONS:') for error in errors), 'invalid push setting was accepted'
        assert all(project_id not in error for error in errors), 'push failure disclosed input'
    assert module.validate(raw + push_lines + (push_enabled + '=true\n').encode())
    print('PASS optional push validator: 4 accepted + 13 rejected fixtures')
    return raw + push_lines


def main() -> None:
    # 업무 배포 명령을 합성 wrapper로 교체해 실패·복구 순서를 검증한다. 결과에는 실제 운영 자원을 사용하지 않는다.
    bash = bash_executable()
    script_for_bash = path_for_bash(bash, SCRIPT)
    python_for_bash = path_for_bash(bash, sys.executable)
    raw = synthetic_environment()
    results = []
    faults = ("checkout", "lock", "dirty", "tracked_env", "untracked", "worktree_list", "env_directory", "environment", "dictionary", "network", "volume", "volume_foreign", "build", "build_timeout", "attempts_over_limit",
              "image_revision", "image_runtime", "inspect_unavailable", "stop", "rename", "run", "revision", "health",
              "health_body", "health_timeout", "success", "transient_health", "rollback_start", "rollback_rename", "rollback_remove", "rollback_health")
    cases = [(name, True, True) for name in faults]
    cases += [("health", True, False), ("success", False, False), ("health", False, False)]
    for fault, exists, running in cases:
        # 준비: 격리된 fixture만 만들고 모든 외부 명령을 명시적인 fake로 교체한다.
        with tempfile.TemporaryDirectory(prefix="translacat-release-probe-") as directory:
            root = Path(directory)
            bins = root / "bin"
            bins.mkdir()
            (root / "scripts").mkdir()
            shutil.copyfile(VALIDATOR, root / "scripts" / VALIDATOR.name)
            (root / "sudachi").mkdir()
            if fault == "env_directory":
                (root / ".env").mkdir()
            else:
                (root / ".env").write_text("EXISTING=preserve-exactly\n")
            if fault != "dictionary":
                (root / "sudachi" / "system_full.dic").write_bytes(b"FAKE-FOR-COMMAND-STUB-ONLY" * 50000)
            original = {NAME: {"id": "old-id", "running": running, "sha": "old-sha", "env": "old-env", "mount": "old-mount"}} if exists else {}
            (root / "state.json").write_text(json.dumps(original))
            (root / "calls.jsonl").write_text("")
            for command in ("git", "docker", "curl", "sleep", "flock"):
                executable = bins / command
                executable.write_text(FAKE.replace("#!/usr/bin/env python3", "#!" + python_for_bash + " -S"), newline="\n")
                executable.chmod(0o755)
            wrappers = {
                "timeout": '#!/usr/bin/env bash\nshift; shift; exec "$@"\n',
                "python3": '#!/usr/bin/env bash\nexec ' + "'" + python_for_bash.replace("'", "'\\''") + "'" + ' -S "$@"\n',
            }
            for command, content in wrappers.items():
                (bins / command).write_text(content, newline="\n")
                (bins / command).chmod(0o755)
            environment = os.environ | {
                "PROBE_STATE": str(root / "state.json"), "PROBE_CALLS": str(root / "calls.jsonl"),
                "PROBE_FAULT": fault, "PROBE_CONTAINER": NAME, "PROBE_SHA": SHA,
                "DEPLOY_ENV_B64": "%%%bad-base64" if fault == "environment" else base64.b64encode(raw).decode(),
                "DEPLOY_HEALTH_ATTEMPTS": "121" if fault == "attempts_over_limit" else "2",
                "DEPLOY_HEALTH_DELAY_SECONDS": "0", "DEPLOY_ROLLBACK_ATTEMPTS": "2",
                "PROBE_HOME": path_for_bash(bash, root),
            }
            environment.pop("DEPLOY_LOCK_FD", None)
            if fault == "transient_health":
                environment.pop("DEPLOY_HEALTH_ATTEMPTS")

            # 실행: fake PATH를 login shell 초기화 이후 설정하며 timeout으로 테스트 자체도 제한한다.
            process = subprocess.run([
                bash, "-lc", 'export PATH="$1:$PATH" HOME="$PROBE_HOME" TMPDIR="$PROBE_HOME"; exec bash "$2" "$3"',
                "bash", path_for_bash(bash, bins), script_for_bash, SHA,
            ], cwd=root, env=environment, capture_output=True, text=True, timeout=30)

            # 자식 명령이 종료된 뒤 격리 상태와 호출 이력을 읽어 이전 서비스의 복구 조건을 대조한다.
            after = json.loads((root / "state.json").read_text())
            calls = [json.loads(line) for line in (root / "calls.jsonl").read_text().splitlines()]

            # 검증: 성공 여부뿐 아니라 원래 container ID/env/mount 보존과 비밀 파일 cleanup을 확인한다.
            assert not list(root.glob("translacat-be-env.*")), (fault, "temporary environment leaked")
            assert not list(root.glob("translacat-be-health.*")), (fault, "temporary health file leaked")
            assert not list(root.glob("translacat-be-worktree.*")), (fault, "temporary worktree file leaked")
            if fault != "env_directory":
                assert (root / ".env").read_text() == "EXISTING=preserve-exactly\n", "existing env was modified"
            failure_logs = list((root / ".translacat-deploy" / "failures").glob("*.log"))
            log_faults = {"revision", "health", "health_body", "health_timeout", "rollback_start",
                          "rollback_rename", "rollback_remove", "rollback_health"}
            if fault in log_faults:
                assert len(failure_logs) == 1, (fault, failure_logs)
                assert "synthetic replacement startup failure" in failure_logs[0].read_text()
            else:
                assert not failure_logs, (fault, failure_logs)
            if fault in ("success", "transient_health"):
                assert process.returncode == 0, process.stderr
                assert after[NAME]["sha"] == SHA and after[NAME]["running"]
                assert after[NAME]["push"] == {
                    'PUSH_INSTALLATIONS_ENABLED': 'true',
                    'PUSH_INSTALLATIONS_MAXIMUMACTIVEPERUSER': '10',
                    'PUSH_INSTALLATIONS_ALLOWEDPROJECTS_DEVELOPMENT_0': '11111111-1111-4111-8111-111111111111',
                }, 'runtime Docker env-file lost the public push configuration'
                if fault == "transient_health":
                    assert after[NAME]["health_checks"] == 3, after[NAME]
                create_volume = next(i for i, call in enumerate(calls) if call[:3] == ["docker", "volume", "create"])
                replacement = next(i for i, call in enumerate(calls) if call[:2] == ["docker", "run"] and "--name" in call)
                assert create_volume < replacement
                mounts = [value for value in calls[replacement] if "novel-audio-spool" in value]
                # Git Bash는 Windows fake 실행 전에 Linux 목적지에 Git 설치 경로를 덧붙일 수 있다.
                assert any(value.startswith("type=volume,src=translacat-be-novel-audio-spool,dst=")
                           and value.endswith("/app/data/novel-audio-spool") for value in mounts), mounts
                if exists:
                    backups = [item for key, item in after.items() if key != NAME]
                    assert len(backups) == 1 and backups[0] == (original[NAME] | {"running": False})
            else:
                assert process.returncode != 0, (fault, "failure reported success")
                if fault.startswith("rollback_"):
                    assert process.returncode == 70 and "CRITICAL" in process.stderr, (fault, process.stderr)
                    preserved = [item for item in after.values() if item["id"] == "old-id"]
                    assert len(preserved) == 1 and preserved[0]["env"] == "old-env" and preserved[0]["mount"] == "old-mount"
                else:
                    assert after == original, (fault, original, after, process.stderr)
                if fault in ("checkout", "lock", "dirty", "tracked_env", "untracked", "worktree_list", "env_directory", "environment", "dictionary", "network", "volume", "volume_foreign", "build", "build_timeout", "attempts_over_limit", "image_revision", "image_runtime", "inspect_unavailable"):
                    assert not any(call[:2] == ["docker", "stop"] for call in calls), (fault, calls)
            results.append({"fault": fault, "previous_exists": exists, "previous_running": running,
                            "exit": process.returncode, "assertions": "PASS"})
            print(f"PASS {fault}: previous={exists}/{running}, exit={process.returncode}")
    print(f"{len(results)}/{len(results)} failure-injection scenarios passed. External operations were fake.")


if __name__ == "__main__":
    main()
