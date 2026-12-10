"""Prepare Japanese novel speech with a local Qwen executable and TranslaCat's admin API."""

import argparse
import base64
import fcntl
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import wave
from pathlib import Path

REFERENCE_HASHES = {
    "qwen-prepared-01": "11cbbcb840c7e76e6b3c4cb9e1851978be9e57a38b99db8ebab5901ce26354bc",
    "qwen-prepared-02": "08f1daacd8c0a21f0afe6f7e82171c0f26735b240249bbff421204ea145f379c",
}
NAROU_ID = re.compile(r"n[0-9]{1,8}[a-z]{1,4}", re.IGNORECASE)
KAKUYOMU_ID = re.compile(r"[1-9][0-9]{0,31}")
HASH = re.compile(r"[a-f0-9]{64}")
OPUS_CONTENT_TYPE = "audio/ogg"


class PreparationError(Exception):
    """An input, model, or server error that can be reported without exposing credentials."""


class RejectRedirect(urllib.request.HTTPRedirectHandler):
    """Keep the administrator credential on the explicitly configured origin."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        """Reject redirects even when the original request method is GET."""
        return None


def parse_work(value):
    """Resolve an N-code, Kakuyomu work ID, or a supported HTTPS work/episode link."""
    if NAROU_ID.fullmatch(value):
        return "syosetu", value.lower()
    if KAKUYOMU_ID.fullmatch(value):
        return "kakuyomu", value

    # 단순 작품 ID와 구분한 뒤, 허용 호스트와 경로만 HTTPS 작품 위치로 해석한다.
    url = urllib.parse.urlsplit(value)
    if url.scheme == "https" and url.netloc == "ncode.syosetu.com":
        match = re.fullmatch(r"/(n[0-9]{1,8}[a-z]{1,4})(?:/[0-9]{1,8})?/?", url.path, re.I)
        if match:
            return "syosetu", match.group(1).lower()
    if url.scheme == "https" and url.netloc == "kakuyomu.jp":
        match = re.fullmatch(r"/works/([1-9][0-9]{0,31})(?:/episodes/[1-9][0-9]{0,31})?/?", url.path)
        if match:
            return "kakuyomu", match.group(1)
    raise PreparationError("Unsupported work ID or link")


class PreparationApi:
    """Use the authenticated BE storage path for planning, upload, and recovery."""

    # 관리자 세션을 지정된 API origin에 고정한다. 루프백 테스트 이외에는 HTTPS를 요구한다.
    def __init__(self, origin, token, platform, work):
        url = urllib.parse.urlsplit(origin)
        if (url.path not in ("", "/")
                or url.query
                or url.fragment
                or url.username
                or (url.scheme != "https"
                    and not (url.scheme == "http" and url.hostname in {"127.0.0.1", "localhost", "::1"}))
                or not url.hostname):
            raise PreparationError("Use a BE HTTPS origin or a loopback QA HTTP origin")
        if not token:
            raise PreparationError("Set NOVEL_PREPARATION_TOKEN to the administrator session token")

        # 자격 확인을 마친 후 origin과 관리자 경로를 구성하고 리디렉션 차단기를 설치한다.
        self.origin = origin.rstrip("/")
        self.root = f"{self.origin}/api/v1/admin/novel/audio-preparation/{platform}/{work}"
        self.platform = platform
        self.token = token
        self.opener = urllib.request.build_opener(RejectRedirect())

    def call(self, suffix, payload=None):
        """Read an admin response or submit a bounded audio part without forwarding credentials."""
        return self.request(self.root + suffix, "GET" if payload is None else "PUT", payload)

    def request(self, url, method, payload=None):
        """Send a product request with the batch credential and bound its response."""
        if not url.startswith(self.origin + "/api/v1/"):
            raise PreparationError("Batch request is outside the configured BE origin")

        # 호스트와 API 범위를 확인한 뒤에만 bearer 토큰을 넣고, 리디렉션이 없는 opener로 전송한다.
        req = urllib.request.Request(
            url,
            method=method,
            data=None if payload is None else json.dumps(payload).encode(),
            headers={"Authorization": f"Bearer {self.token}", "Content-Type": "application/json"},
        )
        try:
            with self.opener.open(req, timeout=90) as response:
                # 상한보다 한 바이트만 더 읽어서 큰 응답을 메모리에 모두 올리기 전에 중단한다.
                raw = response.read(16_000_001)
                if len(raw) > 16_000_000:
                    raise PreparationError("BE response exceeds the preparation limit")
                result = json.loads(raw)
                return result["body"]
        except urllib.error.HTTPError as error:
            # HTTP 실패에는 허용된 형태의 짧은 오류 코드만 결합하고 원래 본문을 전달하지 않는다.
            message = f"BE HTTP {error.code}"
            try:
                body = json.loads(error.read(8192))
                detail = body.get("body")
                code = detail.get("code") if isinstance(detail, dict) else body.get("code")
                if isinstance(code, str) and re.fullmatch(r"[A-Z0-9_]{1,96}", code):
                    message += f" ({code})"
            except (ValueError, AttributeError):
                pass
            raise PreparationError(message) from None

    def episodes(self, limit):
        """Walk the published work index in order, detecting duplicate pages/episodes."""
        visited = set()
        episode_ids = set()
        page = 1
        while page is not None:
            if type(page) is not int or not 1 <= page <= 10_000 or page in visited:
                raise PreparationError("Invalid episode pagination")
            visited.add(page)
            # 이미 방문한 페이지를 거절한 뒤 메타데이터를 읽어 같은 회차를 한 번만 내보낸다.
            response = self.call(f"?page={page}")
            for episode in response["ids"]:
                valid = NAROU_EPISODE.fullmatch(episode) if self.platform == "syosetu" else KAKUYOMU_ID.fullmatch(episode)
                if not valid:
                    raise PreparationError("Invalid episode ID in index")
                if episode in episode_ids:
                    continue
                episode_ids.add(episode)
                yield episode
                if limit is not None and len(episode_ids) >= limit:
                    return
            page = response["nextPage"]


NAROU_EPISODE = re.compile(r"short|0|[1-9][0-9]{0,7}")


def validate_wav(path):
    """Check the complete PCM frame data before retaining or uploading a part."""
    if not path.is_file() or path.stat().st_size > 5_000_000:
        raise PreparationError("Invalid size for prepared WAV")

    # 크기 검사 뒤 컨테이너의 표시 정보와 실제 PCM 프레임 바이트 수를 함께 확인한다.
    with wave.open(str(path), "rb") as audio:
        frames = audio.getnframes()
        if ((audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) != (1, 2, 24000) or
                frames == 0 or len(audio.readframes(frames)) != frames * 2):
            raise PreparationError("Expected complete 24 kHz mono PCM16 WAV")


def prepare_reference(source, destination, voice):
    """Bind a prepared voice ID to the same Fish reference used in the comparison."""
    if hashlib.sha256(source.read_bytes()).hexdigest() != REFERENCE_HASHES[voice]:
        raise PreparationError("Voice reference does not match the selected Qwen preset")

    # 선택한 프리셋의 원본 지문을 확인한 후에만 캐시된 기준 음성을 읽거나 새로 변환한다.
    if not destination.is_file():
        with tempfile.TemporaryDirectory(dir=destination.parent) as directory:
            output = Path(directory) / "reference.wav"
            subprocess.run(
                ["/usr/bin/afconvert", "-f", "WAVE", "-d", "LEI16@24000", "-c", "1", str(source), str(output)],
                check=True, timeout=30, capture_output=True,
            )
            validate_wav(output)
            # 변환 결과를 먼저 검증해 불완전한 파일이 다음 합성의 기준이 되지 않게 한다.
            output.replace(destination)
    validate_wav(destination)


def synthesize(args, reference, text, destination):
    """Generate CPU-only Qwen speech, then atomically persist a complete WAV before upload."""
    with tempfile.TemporaryDirectory(dir=destination.parent) as directory:
        output = Path(directory) / "speech.wav"
        # 한 파트에 대해 이미 로드한 로컬 모델과 독립 실행 명령 중 하나를 선택한다.
        if args.engine_origin:
            synthesize_resident(args.engine_origin, text, output)
        else:
            subprocess.run(
                [str(args.engine.resolve()), "-d", str(args.model.resolve()), "--int4", "-j4", "-l", "Japanese",
                 "--stream", "--ref-audio", str(reference), "--xvector-only", "--text", text, "-o", str(output)],
                check=True, timeout=180, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
        # 프레임 검증까지 성공한 음성만 spool의 확정 경로로 옮긴다.
        validate_wav(output)
        output.replace(destination)


def synthesize_resident(origin, text, output):
    """Request one utterance from the batch's already loaded localhost voice."""
    request = urllib.request.Request(
        origin.rstrip("/") + "/v1/tts",
        data=json.dumps({"text": text, "language": "Japanese"}, ensure_ascii=False).encode(),
        headers={"Content-Type": "application/json"}, method="POST",
    )

    # 로컬 실행기에 고정 길이의 음성 결과만 요청하고 리디렉션을 따르지 않는다.
    opener = urllib.request.build_opener(RejectRedirect())
    with opener.open(request, timeout=180) as response:
        output.write_bytes(response.read(5_000_001))


def encode_opus(source, destination, encoder):
    """Persist a checked Opus file before making any upload request."""
    with tempfile.TemporaryDirectory(dir=destination.parent) as directory:
        output = Path(directory) / "speech.ogg"
        subprocess.run(
            [str(encoder), "-v", "error", "-i", str(source), "-c:a", "libopus", "-b:a", "24k", "-vbr", "off",
             "-frame_duration", "20", "-application", "audio", "-map_metadata", "-1", str(output)],
            check=True, timeout=30, capture_output=True,
        )

        # 인코딩이 끝난 파일의 길이를 확인한 다음 업로드에 사용하는 경로로 원자적으로 옮긴다.
        if not 0 < output.stat().st_size < 5_000_000:
            raise PreparationError("Prepared Opus exceeds the upload limit")
        output.replace(destination)


def run(api, args, spool):
    """Resume from persisted BE assets and publish each episode after its last verified part."""
    counters = {"episodesCompleted": 0, "capturedParts": 0, "synthesisStarts": 0,
                "pendingWavesReused": 0, "savedParts": 0, "paused": False, "episodesPublished": 0}
    reference = spool / "reference.wav"
    prepared = set()
    episodes = api.episodes(args.episodes)

    # 배치 작업을 시작하기 전에 작품의 기대 회차 수를 확인할 수 있도록 추가 한 건까지 읽는다.
    if args.expected_episodes is not None:
        discovered = list(api.episodes(args.expected_episodes + 1))
        if len(discovered) != args.expected_episodes:
            raise PreparationError("The work's episode count changed; no audio was generated")
        episodes = discovered[:args.episodes]
    for episode in episodes:
        query = {"voice": args.voice}
        if args.shared_opus:
            query["contentType"] = OPUS_CONTENT_TYPE
        plan = api.call(f"/{episode}?" + urllib.parse.urlencode(query))
        if not plan["parts"]:
            raise PreparationError(f"No speakable Japanese body for episode {episode}")

        # 서버가 준 회차 개정과 파트 식별자를 기준으로 이미 커밋된 파트와 로컬에만 있는 파트를 구분한다.
        for part in plan["parts"]:
            identity = part["identity"]
            text = part["text"]
            actual_hash = hashlib.sha256(text.encode()).hexdigest()
            if not HASH.fullmatch(identity) or actual_hash != part["textSha256"]:
                raise PreparationError("BE preparation part has an invalid identity")
            wav = spool / f"{identity}.wav"
            audio = spool / f"{identity}.ogg" if args.shared_opus else wav
            if part["ready"] or identity in prepared:
                counters["capturedParts"] += 1
                audio.unlink(missing_ok=True)
                wav.unlink(missing_ok=True)
                continue

            # Preserve uncommitted encoded bytes and any complete WAV from a failed encoding.
            if audio.is_file() or wav.is_file():
                if wav.is_file():
                    validate_wav(wav)
                counters["pendingWavesReused"] += 1
            else:
                if args.max_new_parts is not None and counters["synthesisStarts"] >= args.max_new_parts:
                    counters["paused"] = True
                    return counters
                if not args.engine_origin and not reference.exists():
                    prepare_reference(args.reference, reference, args.voice)
                counters["synthesisStarts"] += 1
                synthesize(args, reference, text, wav)

            # 검증한 WAV를 확보한 뒤 필요할 때만 인코딩하고, 파일이 준비된 다음 업로드 본문을 구성한다.
            if args.shared_opus and not audio.is_file():
                encode_opus(wav, audio, args.ffmpeg)
            payload = {
                "revision": plan["revision"], "segmentId": part["segmentId"], "partIndex": part["partIndex"],
                "voice": args.voice, "textSha256": actual_hash, "audioBase64": base64.b64encode(audio.read_bytes()).decode(),
            }
            if args.shared_opus:
                payload["contentType"] = OPUS_CONTENT_TYPE
            result = api.call(f"/{episode}", payload)
            if result["identity"] != identity:
                raise PreparationError("BE confirmed a different audio identity")

            # 서버가 같은 식별자를 확정한 다음에만 메모리의 완료 표시와 로컬 파일 정리를 수행한다.
            prepared.add(identity)
            counters["savedParts"] += 1
            audio.unlink()
            wav.unlink(missing_ok=True)

        # The server checks the source revision and every stored object before exposing the episode.
        if args.shared_opus:
            publication = urllib.parse.urlencode({"revision": plan["revision"], "voice": args.voice})
            if api.call(f"/{episode}/publication?{publication}", {}) is not True:
                raise PreparationError(f"Episode {episode} publication was not confirmed")
            counters["episodesPublished"] += 1
            print(json.dumps({"episode": episode, "status": "published", **counters}), file=sys.stderr, flush=True)
        counters["episodesCompleted"] += 1
    return counters


def main():
    """Run one work as a one-shot job. Running the same command later resumes it."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", help="Narou N-code, numeric Kakuyomu work ID, or HTTPS work link")
    parser.add_argument("--api-origin", required=True)
    parser.add_argument("--spool", required=True, type=Path)
    engine = parser.add_mutually_exclusive_group(required=True)
    engine.add_argument("--engine", type=Path)
    engine.add_argument("--engine-origin", help="Loopback origin of a model loaded with the selected reference")
    parser.add_argument("--model", type=Path)
    parser.add_argument("--reference", type=Path)
    parser.add_argument("--shared-opus", action="store_true")
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--voice", choices=REFERENCE_HASHES, default="qwen-prepared-01")
    parser.add_argument("--episodes", type=int)
    parser.add_argument("--expected-episodes", type=int, help="Verify the work length before generating audio")
    parser.add_argument("--max-new-parts", type=int, help="Stop after this many new local syntheses")
    args = parser.parse_args()
    if (args.episodes is not None and args.episodes < 1 or
            args.expected_episodes is not None and args.expected_episodes < 1 or
            args.max_new_parts is not None and args.max_new_parts < 0):
        parser.error("Episode limit must be positive; new part limit must be nonnegative")
    if args.engine and (not args.model or not args.reference):
        parser.error("An executable engine requires both --model and --reference")
    if args.engine_origin:
        origin = urllib.parse.urlsplit(args.engine_origin)
        if (origin.scheme != "http" or origin.hostname not in {"127.0.0.1", "::1"}
                or origin.path not in {"", "/"} or origin.username or origin.query or origin.fragment):
            parser.error("Use the engine's HTTP loopback origin")


    # CLI 옵션을 확인한 뒤 배치 자격을 읽는다. spool은 API 위치·작품·보이스별로 분리한다.
    try:
        platform, work = parse_work(args.work)
        api = PreparationApi(args.api_origin, os.environ.get("NOVEL_PREPARATION_TOKEN"), platform, work)
        origin = hashlib.sha256(args.api_origin.rstrip("/").encode()).hexdigest()[:16]
        spool = (args.spool / origin / platform / work / args.voice).resolve()
        spool.mkdir(mode=0o700, parents=True, exist_ok=True)

        # 동일 작업의 두 실행이 같은 음성 파일을 쓰지 않도록 비차단 잠금을 얻은 경우에만 시작한다.
        with (spool / "job.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            print(json.dumps(run(api, args, spool)))
        return 0
    except KeyboardInterrupt:
        print("Preparation interrupted. Run the same command to resume.", file=sys.stderr)
        return 130
    except (PreparationError, OSError, ValueError, KeyError, TypeError, wave.Error,
            subprocess.SubprocessError) as error:
        message = str(error) if isinstance(error, PreparationError) else type(error).__name__
        print(f"Preparation stopped ({message}). Run the same command to resume.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
