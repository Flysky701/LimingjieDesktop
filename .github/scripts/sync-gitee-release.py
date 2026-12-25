"""Publish GitHub releases and their eligible attachments to the Gitee mirror."""

import hashlib
import http.client
import io
import json
import os
import socket
import ssl
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit
from urllib.request import Request, urlopen
from uuid import uuid4


GITHUB_REPO = "https://github.com/Flysky701/LimingjieDesktop"
GITEE_REPO = "https://gitee.com/flysky701/limingjie-desktop"
GITHUB_RELEASES = "https://api.github.com/repos/Flysky701/LimingjieDesktop/releases"
GITEE_RELEASES = "https://gitee.com/api/v5/repos/flysky701/limingjie-desktop/releases"
MAX_ATTACHMENT_BYTES = 100_000_000
USER_AGENT = "LimingjieDesktop-release-mirror"

RETRYABLE_STATUS_CODES = frozenset({408, 429, 500, 502, 503, 504})
CONNECT_TIMEOUT = 30
API_TIMEOUT = 30
API_MAX_ATTEMPTS = 3
API_RETRY_BASE_DELAY = 5.0
DOWNLOAD_TIMEOUT = 120
DOWNLOAD_CHUNK_BYTES = 256 * 1024
DOWNLOAD_MAX_ATTEMPTS = 3
UPLOAD_CHUNK_BYTES = 64 * 1024
UPLOAD_WRITE_TIMEOUT = 60
UPLOAD_RESPONSE_TIMEOUT = 180
UPLOAD_MAX_ATTEMPTS = 3
UPLOAD_RETRY_BASE_DELAY = 15.0
PROGRESS_INTERVAL_SECONDS = 30.0
MIN_UPLOAD_SPEED_BPS = 32 * 1024
LOW_SPEED_ABORT_SECONDS = 120.0
FINISH_GRACE_SECONDS = 300.0
SINGLE_TAG_WAIT_SECONDS = 600
BACKFILL_TAG_WAIT_SECONDS = 60
BACKFILL_GITHUB_SCAN_LIMIT = 10
BACKFILL_GITEE_SCAN_LIMIT = 20


class SlowUploadError(TimeoutError):
    """Raised when attachment upload throughput stays below the minimum floor."""


def gitee_auth_headers(token):
    return {"Authorization": f"Bearer {token}"}


def github_headers():
    token = os.environ.get("GITHUB_TOKEN")
    return {"Authorization": f"Bearer {token}"} if token else {}


def retry_delay(attempt, base_delay, error=None):
    delay = min(base_delay * (2 ** (attempt - 1)), 60.0)
    if isinstance(error, HTTPError) and error.headers:
        retry_after = error.headers.get("Retry-After")
        if retry_after:
            try:
                delay = min(max(float(retry_after), delay), 60.0)
            except ValueError:
                pass
    return delay


def configure_keepalive(sock):
    if sock is None:
        return
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except OSError:
        return
    for option_name, value in (("TCP_KEEPIDLE", 30), ("TCP_KEEPINTVL", 15), ("TCP_KEEPCNT", 4)):
        option = getattr(socket, option_name, None)
        if option is not None:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, option, value)
            except OSError:
                pass


def json_request(url, method="GET", *, headers=None, data=None, timeout=API_TIMEOUT, retry=None):
    if retry is None:
        retry = method in {"GET", "PATCH"}
    attempts = API_MAX_ATTEMPTS if retry else 1
    request_headers = {"User-Agent": USER_AGENT, "Accept": "application/json", **(headers or {})}
    for attempt in range(1, attempts + 1):
        request = Request(url, data=data, method=method, headers=request_headers)
        try:
            with urlopen(request, timeout=timeout) as response:
                return json.load(response)
        except HTTPError as error:
            if error.code in RETRYABLE_STATUS_CODES and attempt < attempts:
                delay = retry_delay(attempt, API_RETRY_BASE_DELAY, error)
                print(
                    f"Retrying {method} {url} after HTTP {error.code} ({attempt}/{attempts}) in {delay:.0f}s",
                    flush=True,
                )
                time.sleep(delay)
                continue
            raise
        except (URLError, TimeoutError, http.client.HTTPException, OSError) as error:
            if attempt < attempts:
                delay = retry_delay(attempt, API_RETRY_BASE_DELAY)
                print(
                    f"Retrying {method} {url} after {error} ({attempt}/{attempts}) in {delay:.0f}s",
                    flush=True,
                )
                time.sleep(delay)
                continue
            raise


def tag_refs(repository, tag):
    ref = f"refs/tags/{tag}"
    result = subprocess.run(
        ["git", "-c", "credential.helper=", "ls-remote", "--tags", repository + ".git", ref, ref + "^{}"],
        check=True, capture_output=True, text=True, timeout=30,
    )
    return {name: sha for sha, name in (line.split("\t") for line in result.stdout.splitlines())}


def wait_for_tag(tag, wait_seconds=SINGLE_TAG_WAIT_SECONDS):
    github_refs = tag_refs(GITHUB_REPO, tag)
    ref = f"refs/tags/{tag}"
    if ref not in github_refs:
        raise RuntimeError(f"GitHub tag is missing: {tag}")

    deadline = time.monotonic() + wait_seconds
    while True:
        try:
            gitee_refs = tag_refs(GITEE_REPO, tag)
        except subprocess.SubprocessError as error:
            if time.monotonic() >= deadline:
                raise RuntimeError(f"Failed to query Gitee tag {tag}: {error}") from error
            print(f"Transient Gitee tag lookup failure for {tag}: {error}", flush=True)
            time.sleep(min(30, max(1.0, deadline - time.monotonic())))
            continue
        if gitee_refs == github_refs:
            return github_refs.get(ref + "^{}", github_refs[ref])
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Gitee tag has not caught up: {tag}. Retry after the code mirror syncs.")
        print(f"Waiting for Gitee to mirror {tag}", flush=True)
        time.sleep(min(30, max(1.0, deadline - time.monotonic())))


def release_description(release):
    notes = (release.get("body") or "").rstrip()
    links = [f"[GitHub 原始发行版]({release['html_url']})"]
    for asset in release["assets"]:
        name = asset["name"].replace("[", r"\[").replace("]", r"\]")
        links.append(f"- [{name}](<{asset['browser_download_url']}>)")
    return "\n\n".join(filter(None, [notes, "\n".join(links)]))


def release_fields(release):
    tag = release["tag_name"]
    return {
        "tag_name": tag,
        "name": release.get("name") or tag,
        "body": release_description(release),
        "prerelease": release["prerelease"],
    }


def release_metadata_matches(existing, release):
    fields = release_fields(release)
    return all(existing.get(key) == value for key, value in fields.items())


def fetch_existing_release(tag, token):
    try:
        return json_request(
            f"{GITEE_RELEASES}/tags/{quote(tag, safe='')}",
            headers=gitee_auth_headers(token),
        )
    except HTTPError as error:
        if error.code != 404:
            raise
        return None


def upsert_release(release, commit, token, existing=None):
    fields = release_fields(release)
    if existing is not None and all(existing.get(key) == value for key, value in fields.items()):
        return existing["id"]

    if existing is None:
        fields["target_commitish"] = commit
        url, method = GITEE_RELEASES, "POST"
    else:
        url, method = f"{GITEE_RELEASES}/{existing['id']}", "PATCH"
    fields["access_token"] = token
    return json_request(
        url, method, headers={"Content-Type": "application/json"},
        data=json.dumps(fields, ensure_ascii=False).encode("utf-8"),
    )["id"]


def download_asset(asset, destination):
    url = asset["browser_download_url"]
    if not url.startswith(GITHUB_REPO + "/releases/download/"):
        raise RuntimeError(f"Unexpected GitHub asset URL for {asset['name']}")

    for attempt in range(1, DOWNLOAD_MAX_ATTEMPTS + 1):
        digest = hashlib.sha256()
        total = 0
        try:
            with urlopen(Request(url, headers={"User-Agent": USER_AGENT}), timeout=DOWNLOAD_TIMEOUT) as response:
                with open(destination, "wb") as output:
                    while True:
                        chunk = response.read(DOWNLOAD_CHUNK_BYTES)
                        if not chunk:
                            break
                        total += len(chunk)
                        if total > MAX_ATTACHMENT_BYTES:
                            raise RuntimeError(f"GitHub download exceeds limit: {asset['name']}")
                        output.write(chunk)
                        digest.update(chunk)
            break
        except HTTPError as error:
            if error.code in RETRYABLE_STATUS_CODES and attempt < DOWNLOAD_MAX_ATTEMPTS:
                delay = retry_delay(attempt, API_RETRY_BASE_DELAY, error)
                print(
                    f"Retrying download for {asset['name']} after HTTP {error.code} "
                    f"({attempt}/{DOWNLOAD_MAX_ATTEMPTS}) in {delay:.0f}s",
                    flush=True,
                )
                time.sleep(delay)
                continue
            raise
        except (URLError, TimeoutError, http.client.HTTPException, OSError) as error:
            if attempt < DOWNLOAD_MAX_ATTEMPTS:
                delay = retry_delay(attempt, API_RETRY_BASE_DELAY)
                print(
                    f"Retrying download for {asset['name']} after {error} "
                    f"({attempt}/{DOWNLOAD_MAX_ATTEMPTS}) in {delay:.0f}s",
                    flush=True,
                )
                time.sleep(delay)
                continue
            raise

    if total != asset["size"]:
        raise RuntimeError(f"GitHub download size mismatch: {asset['name']}")
    if asset.get("digest") and f"sha256:{digest.hexdigest()}" != asset["digest"]:
        raise RuntimeError(f"GitHub download checksum mismatch: {asset['name']}")
    return destination


def fetch_attachments(release_id, token):
    url = f"{GITEE_RELEASES}/{release_id}/attach_files"
    entries = json_request(url, headers=gitee_auth_headers(token))
    return {(entry.get("name") or entry.get("file_name")): entry for entry in entries}


def attachment_matches(attachments, name, expected_size):
    if name not in attachments:
        return False
    existing_size = attachments[name].get("size")
    if isinstance(existing_size, int) and expected_size != existing_size:
        raise RuntimeError(f"Existing Gitee attachment differs in size: {name}")
    return True


def read_upload_response(conn, url):
    response = conn.getresponse()
    raw_body = response.read()
    if 200 <= response.status < 300:
        return json.loads(raw_body.decode("utf-8")) if raw_body.strip() else {}
    raise HTTPError(url, response.status, response.reason, response.headers, io.BytesIO(raw_body))


def upload_multipart_file(url, asset, file_path, token):
    boundary = uuid4().hex
    name = asset["name"]
    if any(char in name for char in '\r\n"\\'):
        raise RuntimeError(f"Unsupported attachment name: {name!r}")

    file_size = os.path.getsize(file_path)
    if file_size != asset["size"]:
        raise RuntimeError(f"Local asset size mismatch for {name}: {file_size} != {asset['size']}")

    prefix = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="access_token"\r\n\r\n{token}\r\n'
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
        'Content-Type: application/octet-stream\r\n\r\n'
    ).encode("utf-8")
    suffix = f"\r\n--{boundary}--\r\n".encode("ascii")
    total_length = len(prefix) + file_size + len(suffix)

    parsed = urlsplit(url)
    path = parsed.path + (f"?{parsed.query}" if parsed.query else "")
    if parsed.scheme == "https":
        conn = http.client.HTTPSConnection(
            parsed.hostname, parsed.port, timeout=CONNECT_TIMEOUT,
            context=ssl.create_default_context(),
        )
    elif parsed.scheme == "http":
        conn = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=CONNECT_TIMEOUT)
    else:
        raise RuntimeError(f"Unsupported upload scheme: {parsed.scheme}")

    started_at = time.monotonic()
    window_start = started_at
    window_sent = 0
    sent = 0
    slow_seconds = 0.0

    try:
        conn.connect()
        configure_keepalive(conn.sock)
        conn.sock.settimeout(UPLOAD_WRITE_TIMEOUT)
        conn.putrequest("POST", path)
        conn.putheader("User-Agent", USER_AGENT)
        conn.putheader("Accept", "application/json")
        conn.putheader("Content-Type", f"multipart/form-data; boundary={boundary}")
        conn.putheader("Content-Length", str(total_length))
        conn.putheader("Connection", "close")
        conn.endheaders()

        try:
            conn.send(prefix)
            with open(file_path, "rb") as stream:
                while True:
                    chunk = stream.read(UPLOAD_CHUNK_BYTES)
                    if not chunk:
                        break
                    conn.send(chunk)
                    sent += len(chunk)
                    now = time.monotonic()
                    window_elapsed = now - window_start
                    if window_elapsed >= PROGRESS_INTERVAL_SECONDS:
                        recent_bps = (sent - window_sent) / window_elapsed
                        avg_bps = sent / max(now - started_at, 1e-6)
                        percent = (sent * 100.0 / file_size) if file_size else 100.0
                        print(
                            f"Sent {sent} / {file_size} bytes ({percent:.1f}%, "
                            f"recent {recent_bps / 1024:.1f} KiB/s, avg {avg_bps / 1024:.1f} KiB/s)",
                            flush=True,
                        )
                        remaining = file_size - sent
                        if recent_bps < MIN_UPLOAD_SPEED_BPS and remaining > recent_bps * FINISH_GRACE_SECONDS:
                            slow_seconds += window_elapsed
                            if slow_seconds >= LOW_SPEED_ABORT_SECONDS:
                                raise SlowUploadError(
                                    f"Upload speed stayed below {MIN_UPLOAD_SPEED_BPS / 1024:.0f} KiB/s "
                                    f"for {slow_seconds:.0f}s (recent {recent_bps / 1024:.1f} KiB/s)"
                                )
                        else:
                            slow_seconds = 0.0
                        window_start = now
                        window_sent = sent
            conn.send(suffix)
        except (BrokenPipeError, ConnectionResetError) as write_error:
            try:
                if conn.sock is not None:
                    conn.sock.settimeout(5)
                return read_upload_response(conn, url)
            except HTTPError:
                raise
            except Exception:
                raise write_error from None

        if conn.sock is not None:
            conn.sock.settimeout(UPLOAD_RESPONSE_TIMEOUT)
        return read_upload_response(conn, url)
    finally:
        conn.close()


def upload_asset(release_id, asset, file_path, token):
    url = f"{GITEE_RELEASES}/{release_id}/attach_files"
    name, size = asset["name"], asset["size"]

    for attempt in range(1, UPLOAD_MAX_ATTEMPTS + 1):
        if attempt > 1 and attachment_matches(fetch_attachments(release_id, token), name, size):
            print(f"Attachment already present on Gitee after retry check: {name}", flush=True)
            return

        print(f"Uploading {name} ({size} bytes, attempt {attempt}/{UPLOAD_MAX_ATTEMPTS})", flush=True)
        started_at = time.monotonic()
        try:
            upload_multipart_file(url, asset, file_path, token)
        except HTTPError as error:
            if error.code == 413:
                print(f"Gitee attachment limit reached for {name}. GitHub download link is available.", flush=True)
                return
            if error.code not in RETRYABLE_STATUS_CODES:
                body = error.read().decode("utf-8", errors="replace").replace(token, "***").strip()
                if body:
                    print(f"Gitee upload rejected for {name} (HTTP {error.code}): {body[:300]}", flush=True)
                raise
            last_error = error
        except (SlowUploadError, TimeoutError, http.client.HTTPException, OSError) as error:
            last_error = error
        else:
            elapsed = max(time.monotonic() - started_at, 1e-6)
            print(
                f"Uploaded {name} ({size} bytes in {elapsed:.1f}s, avg {size / elapsed / 1024:.1f} KiB/s)",
                flush=True,
            )
            return

        print(
            f"Upload attempt {attempt}/{UPLOAD_MAX_ATTEMPTS} failed for {name}: {last_error}",
            flush=True,
        )
        if attempt < UPLOAD_MAX_ATTEMPTS:
            delay = retry_delay(attempt, UPLOAD_RETRY_BASE_DELAY, last_error)
            print(f"Waiting {delay:.0f}s before retrying {name}", flush=True)
            time.sleep(delay)
        else:
            try:
                if attachment_matches(fetch_attachments(release_id, token), name, size):
                    print(f"Attachment appeared on Gitee after interrupted upload: {name}", flush=True)
                    return
            except (URLError, HTTPError, TimeoutError, http.client.HTTPException, OSError):
                pass
            raise last_error


def sync_assets(release_id, assets, token, existing_attachments=None):
    attachments = (
        existing_attachments if existing_attachments is not None else fetch_attachments(release_id, token)
    )
    for asset in sorted(assets, key=lambda item: item["size"]):
        name, size = asset["name"], asset["size"]
        if size > MAX_ATTACHMENT_BYTES:
            print(f"Using the GitHub download link for {name} ({size} bytes)", flush=True)
        elif attachment_matches(attachments, name, size):
            print(f"Attachment already present: {name}", flush=True)
        else:
            with tempfile.TemporaryDirectory(prefix="gitee-mirror-") as temp_dir:
                temp_path = os.path.join(temp_dir, "asset.bin")
                download_asset(asset, temp_path)
                upload_asset(release_id, asset, temp_path, token)


def select_backfill_releases(github_releases, gitee_by_tag):
    published = [release for release in github_releases if not release.get("draft")]
    if not published:
        return []

    selected = []
    seen = set()

    def add(release):
        tag = release["tag_name"]
        if tag not in seen:
            seen.add(tag)
            selected.append(release)

    add(published[0])
    latest_stable = next((release for release in published if not release.get("prerelease")), None)
    if latest_stable is not None:
        add(latest_stable)
    for release in published:
        if release["tag_name"] in gitee_by_tag:
            add(release)
    return selected


def sync_release(release, token, *, tag_wait_seconds, existing_release=None):
    tag = release["tag_name"]
    existing = existing_release if existing_release is not None else fetch_existing_release(tag, token)

    if existing is not None and release_metadata_matches(existing, release):
        attachments = fetch_attachments(existing["id"], token)
        eligible = [asset for asset in release["assets"] if asset["size"] <= MAX_ATTACHMENT_BYTES]
        if all(attachment_matches(attachments, asset["name"], asset["size"]) for asset in eligible):
            print(f"Release already synced: {tag}", flush=True)
            return
        sync_assets(existing["id"], release["assets"], token, existing_attachments=attachments)
        print(f"Gitee release: {GITEE_REPO}/releases/tag/{quote(tag, safe='')}", flush=True)
        return

    commit = wait_for_tag(tag, wait_seconds=tag_wait_seconds) if existing is None else None
    release_id = upsert_release(release, commit, token, existing=existing)
    sync_assets(release_id, release["assets"], token)
    print(f"Gitee release: {GITEE_REPO}/releases/tag/{quote(tag, safe='')}", flush=True)


def main():
    token = os.environ.get("GITEE_RELEASE_TOKEN")
    if not token:
        raise SystemExit("Set the GITEE_RELEASE_TOKEN GitHub Actions secret before mirroring releases.")

    tag = os.environ.get("RELEASE_TAG", "").strip()
    gh_headers = github_headers()

    if tag:
        release = json_request(
            f"{GITHUB_RELEASES}/tags/{quote(tag, safe='')}",
            headers=gh_headers,
        )
        if release["draft"] or release["tag_name"] != tag:
            raise SystemExit("Only the requested published GitHub release can be mirrored.")
        sync_release(release, token, tag_wait_seconds=SINGLE_TAG_WAIT_SECONDS)
        return

    github_releases = json_request(
        f"{GITHUB_RELEASES}?per_page={BACKFILL_GITHUB_SCAN_LIMIT}",
        headers=gh_headers,
    )
    gitee_releases = json_request(
        f"{GITEE_RELEASES}?per_page={BACKFILL_GITEE_SCAN_LIMIT}&direction=desc",
        headers=gitee_auth_headers(token),
    )
    gitee_by_tag = {release["tag_name"]: release for release in gitee_releases}
    targets = select_backfill_releases(github_releases, gitee_by_tag)
    if not targets:
        print("No published GitHub releases found to mirror.", flush=True)
        return

    failures = []
    for release in targets:
        target_tag = release["tag_name"]
        try:
            sync_release(
                release,
                token,
                tag_wait_seconds=BACKFILL_TAG_WAIT_SECONDS,
                existing_release=gitee_by_tag.get(target_tag),
            )
        except Exception as error:
            print(f"Failed to mirror {target_tag}: {error}", flush=True)
            failures.append((target_tag, error))

    if failures:
        summary = ", ".join(f"{failed_tag}: {error}" for failed_tag, error in failures)
        raise SystemExit(f"Gitee mirror backfill failed for {len(failures)} release(s): {summary}")


if __name__ == "__main__":
    main()
