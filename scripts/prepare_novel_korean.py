"""Warm the normal Korean reader cache for a finite work using its existing translation API."""

import argparse
import json
import os
import re
import sys
import time
import uuid

from prepare_novel_qwen import HASH, PreparationApi, PreparationError, parse_work

IN_PROGRESS = {"QUEUED", "RUNNING"}
JOB_ID = re.compile(r"[a-zA-Z0-9_-]{1,96}")


def ready(snapshot, revision):
    """A revision is ready only once the normal reader reports durable completion."""
    # 완료 상태를 확인하기 전에 대상 회차 개정을 확인해 이전 번역을 재사용하지 않게 한다.
    if snapshot["revision"] != revision:
        raise PreparationError("Reader source revision changed")
    return snapshot["state"] == "SUCCEEDED" and snapshot.get("durableComplete") is True


def wait_for_translation(api, url, revision, snapshot):
    """Wait for the saved job without resubmitting a potentially billed request."""
    deadline = time.monotonic() + 900
    while snapshot["state"] in IN_PROGRESS:
        # 현재 회차의 작업과 개정만 폴링한다. 대기 기한에 도달하더라도 여기에 재제출을 추가하지 않는다.
        job = snapshot.get("jobId")
        if not isinstance(job, str) or not JOB_ID.fullmatch(job) or snapshot["revision"] != revision:
            raise PreparationError("Translation job no longer matches the reader")
        if time.monotonic() > deadline:
            raise PreparationError("Translation is still active; recheck it on resume")
        time.sleep(3)
        snapshot = api.request(f"{url}/translations/{job}", "GET")

    # 진행 상태로부터 벗어난 뒤 실제 완료 지표까지 확인해야 부분 결과를 데운 캐시로 집계하지 않는다.
    if not ready(snapshot, revision):
        raise PreparationError("Reader did not report a durable completed translation")


def warm_episode(api, origin, platform, work, episode):
    """Reuse current translations, join an active job, or start one new translation."""
    url = f"{origin}/api/v1/{platform}/{work}/episodes/{episode}"
    snapshot = api.request(f"{url}/reader?targetLanguage=ko", "GET")
    revision = snapshot["revision"]
    if not isinstance(revision, str) or not HASH.fullmatch(revision):
        raise PreparationError("Invalid reader revision")
    if ready(snapshot, revision):
        return "reused"
    if snapshot["state"] in IN_PROGRESS:
        wait_for_translation(api, url, revision, snapshot)
        return "joined"
    if snapshot["state"] != "SOURCE_READY":
        raise PreparationError("Existing translation needs the reader's explicit recovery")

    # 같은 회차와 버전을 다시 실행할 때도 동일한 기존 요청을 조회한다.
    key = str(uuid.uuid5(uuid.NAMESPACE_URL, f"{url}/ko/{revision}"))
    request = {"revision": revision, "idempotencyKey": key, "retryFailed": False, "targetLanguage": "ko"}
    snapshot = api.request(f"{url}/translations", "POST", request)
    wait_for_translation(api, url, revision, snapshot)
    return "completed"


def main():
    """Verify the published episode count before touching the work's translation cache."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work")
    parser.add_argument("--api-origin", required=True)
    parser.add_argument("--expected-episodes", required=True, type=int)
    parser.add_argument("--limit", type=int)
    opts = parser.parse_args()
    if opts.expected_episodes < 1 or opts.limit is not None and not 1 <= opts.limit <= opts.expected_episodes:
        parser.error("Use a positive episode count and a limit within the work")


    # 입력 범위를 검증한 뒤 지정한 작업의 공개 회차 수를 대조하고, 예상 수가 정확히 일치할 때만 번역을 시작한다.
    try:
        platform, work = parse_work(opts.work)
        origin = opts.api_origin.rstrip("/")
        api = PreparationApi(origin, os.environ.get("NOVEL_PREPARATION_TOKEN"), platform, work)
        episodes = list(api.episodes(opts.expected_episodes + 1))
        if len(episodes) != opts.expected_episodes:
            raise PreparationError("The work's episode count changed; no jobs started")

        # 유효한 회차 목록에서 지정 수만큼 순서대로 시작하거나 기존 작업과 합류한다.
        for episode in episodes[:opts.limit]:
            result = warm_episode(api, origin, platform, work, episode)
            print(json.dumps({"episode": episode, "status": result}), flush=True)
        return 0
    except KeyboardInterrupt:
        return 130
    except (PreparationError, OSError, ValueError, KeyError, TypeError) as error:
        message = str(error) if isinstance(error, PreparationError) else type(error).__name__
        print(f"Translation batch stopped ({message}). Resume by checking the existing reader state.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
