#!/usr/bin/env python3
"""Reject private data in this public repository.

Usage:
  python3 tools/check_public.py [path ...]     (default: every git-tracked file)

Fails on private addresses (RFC 1918, CGNAT 100.64/10, link-local 169.254/16 and IPv6 unique local
fc00::/7), personal home paths and credential-looking strings. The RFC 5737 documentation ranges, loopback
and CIDR network ranges pass. UTF-8 and UTF-16 text is read, and of a symlink the target it names. The exit
status is 1 on any finding and 2 when git fails or a file cannot be read.

Not read: files with a binary suffix, file names, UTF-32 and double percent-encoding. IPv6 link-local
(fe80::/10) passes. Commit history is left to betterleaks, which looks for secrets only.
"""
import argparse
import ipaddress
import os
import re
import subprocess
import sys

BINARY_SUFFIXES = (
    ".c4z", ".zip", ".png", ".jpg", ".jpeg", ".gif", ".ico", ".webp", ".pdf", ".gz", ".tgz", ".pyc", ".woff",
    ".woff2", ".ttf", ".otf", ".mp3", ".mp4", ".jar",
)
# An underscore next to an address (host_<ip>, <ip>_backup) does not hide it.
PRIVATE_IP = re.compile(
    r"(?<![A-Za-z0-9])(?:10(?:\.\d{1,3}){3}|"
    r"(?:100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])|192\.168|169\.254|172\.(?:1[6-9]|2\d|3[01]))"
    r"(?:\.\d{1,3}){2})(?![A-Za-z0-9])"
)
# Only a candidate: scan_text keeps what parses as an address.
PRIVATE_IP6 = re.compile(r"(?<![0-9A-Za-z:])f[cd][0-9a-f]{2}:[0-9a-f:]+", re.IGNORECASE)
CIDR_SUFFIX = re.compile(r"/(\d{1,3})(?![0-9A-Za-z_/-]|\.[0-9A-Za-z])")
DOC_IP_PREFIXES = ("192.0.2.", "198.51.100.", "203.0.113.", "127.", "0.0.0.0")
# The path patterns below see a line after unescape(), so they only spell the plain forms.
# With a drive letter, or from a bare backslash (no drive, and UNC shares).
WINDOWS_HOME = re.compile(r"(?:\b[A-Za-z]:[\\/]|\\)Users[\\/](\w[\w.-]*)", re.IGNORECASE)
# The same folder as Git Bash, WSL, Cygwin and Docker Desktop write it.
POSIX_DRIVE_HOME = re.compile(
    r"(?:/(?:mnt|cygdrive|host_mnt|run/desktop/mnt/host)/|(?<![A-Za-z0-9_.)}~-])/)[a-z]/Users/(\w[\w.-]*)",
    re.IGNORECASE,
)
UNIX_HOME = re.compile(
    r"(?:/home|(?:/System/Volumes/Data|/Volumes/[^/\\\"'\n]+|(?<![A-Za-z0-9_.)}~-]))/Users)/(\w[\w.-]*)"
)
WSL_UNC_HOME = re.compile(r"\\wsl(?:\.localhost|\$)\\[^\\]+\\home\\(\w[\w.-]*)", re.IGNORECASE)
# A home folder flattened into one directory name, as agent transcript folders are.
SLUG_HOME = re.compile(r"(?:\b[A-Za-z]--Users|(?<![\w-])-(?:home|Users))-(\w+)")
ROOT_HOME = re.compile(r"(?<![A-Za-z0-9_.)}~-])/root(?:/[A-Za-z0-9._-]+|(?![A-Za-z0-9_.-]))")
ALLOWED_USERS = {"user", "users", "example", "runner", "public"}
TOKEN = re.compile(
    r"\b(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|pcp_board_[A-Za-z0-9]{20,}|"
    r"sk-[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16})\b|-----BEGIN [A-Z ]*PRIVATE KEY-----"
)


def scan_data(data):
    """Return (line number, kind, matched text) for one file's bytes.

    A file with a NUL byte is read line by line as UTF-8 and as UTF-16 in both byte orders and at both
    alignments. That needs no BOM and covers files that mix the two.
    """
    if b"\x00" not in data:
        return list(scan_text(data.decode("utf-8", "replace")))
    findings = []
    for lineno, raw in enumerate(data.split(b"\n"), 1):
        views = [raw.decode("utf-8", "replace")]
        padded = b"\0" + raw + b"\0"  # keeps the first and last characters whole at either alignment
        views += [padded[start:].decode(enc, "replace") for start in (0, 1) for enc in ("utf-16-le", "utf-16-be")]
        found = dict.fromkeys((kind, text) for view in views for _, kind, text in scan_text(view))
        # A misaligned view can lose the first character of a match; keep only the whole one.
        findings.extend(
            (lineno, kind, text)
            for kind, text in found
            if not any(k == kind and text != other and text in other for k, other in found)
        )
    return findings


def unescape(line):
    """Undo the escaping and percent-encoding that hide a path's separators."""
    line = re.sub(r"%(3A|5C|2F)", lambda m: chr(int(m.group(1), 16)), line, flags=re.IGNORECASE)
    line = re.sub(r"\\+", r"\\", line).replace("\\:", ":").replace("\\/", "/")
    # A written "\n" right before a path would otherwise count as part of the word in front of it.
    return re.sub(r"\\[nrt](?=/|\\Users|[A-Za-z]:)", " ", line)


def _is_cidr_network(line, match):
    """Return True only for a private IPv4 CIDR network address, never a URL or host."""
    before = line[:match.start()]
    token_before = before.rsplit(None, 1)[-1] if before and not before[-1].isspace() else ""
    if "://" in token_before:
        return False
    suffix = CIDR_SUFFIX.match(line, match.end())
    if not suffix:
        return False
    try:
        net = ipaddress.ip_network(f"{match.group(0)}/{suffix.group(1)}", strict=True)
    except ValueError:
        return False
    return net.prefixlen < net.max_prefixlen


def _is_ip6(text):
    try:
        ipaddress.IPv6Address(text)
    except ValueError:
        return False
    return True


def scan_text(text):
    """Yield (line number, kind, matched text) for private data in one file's text."""
    for lineno, line in enumerate(text.splitlines(), 1):
        for m in PRIVATE_IP.finditer(line):
            ip = m.group(0)
            if ip.startswith(DOC_IP_PREFIXES):
                continue
            if _is_cidr_network(line, m):
                continue
            yield lineno, "private IPv4 address", ip
        for m in PRIVATE_IP6.finditer(line):
            ip = m.group(0)
            # A colon of the sentence around it is not part of the address.
            if ip.endswith(":") and not ip.endswith("::"):
                ip = ip[:-1]
            if not _is_ip6(ip) or _is_cidr_network(line, m):
                continue
            yield lineno, "private IPv6 address", ip
        plain = unescape(line)
        win_spans = []
        for m in WINDOWS_HOME.finditer(plain):
            win_spans.append(m.span())
            if m.group(1).lower() not in ALLOWED_USERS:
                yield lineno, "personal Windows home path", m.group(0)
        for pattern in (POSIX_DRIVE_HOME, WSL_UNC_HOME):
            for m in pattern.finditer(plain):
                if m.group(1).lower() not in ALLOWED_USERS:
                    yield lineno, "personal Windows home path", m.group(0)
        for m in SLUG_HOME.finditer(plain):
            if m.group(1).lower() not in ALLOWED_USERS:
                yield lineno, "personal home path", m.group(0)
        for m in UNIX_HOME.finditer(plain):
            if any(ws <= m.start() and m.end() <= we for ws, we in win_spans):
                continue
            if m.group(1).lower() not in ALLOWED_USERS:
                yield lineno, "personal home path", m.group(0)
        for m in ROOT_HOME.finditer(plain):
            # Skip XML/HTML closing tags like </root>.
            if (
                m.group(0) == "/" + "root"
                and m.start() > 0
                and plain[m.start() - 1] == "<"
                and plain[m.end():m.end() + 1] == ">"
            ):
                continue
            yield lineno, "personal home path", m.group(0)
        for m in TOKEN.finditer(line):
            yield lineno, "credential-like token", m.group(0)[:8] + "..."


def git_files():
    """Every tracked file of the whole repository, as paths from the current folder."""
    try:
        r = subprocess.run(["git", "ls-files", "-z", "--", ":/"], capture_output=True)
    except OSError as exc:
        raise RuntimeError(f"git ls-files failed: {exc}") from exc
    if r.returncode != 0:
        detail = r.stderr.decode("utf-8", "replace").strip()
        msg = f"git ls-files failed (exit {r.returncode})"
        if detail:
            msg += f": {detail}"
        raise RuntimeError(msg)
    files = [os.fsdecode(f) for f in r.stdout.split(b"\0") if f]
    if not files:
        raise RuntimeError("git ls-files returned no tracked files")
    return files


def scan_paths(paths):
    """Return the findings in the files. Raise OSError for a path that cannot be read."""
    findings = []
    for path in paths:
        if os.path.islink(path):
            # Git stores the target's name, so that is what gets published.
            data = os.fsencode(os.readlink(path))
        elif path.lower().endswith(BINARY_SUFFIXES) and os.path.isfile(path):
            continue
        else:
            with open(path, "rb") as fh:
                data = fh.read()
        findings.extend((path, *f) for f in scan_data(data))
    return findings


def main(argv=None):
    ap = argparse.ArgumentParser(description="Reject private data in this public repository.")
    ap.add_argument("paths", nargs="*", help="files to scan (default: every git-tracked file)")
    args = ap.parse_args(argv)
    if args.paths:
        paths = args.paths
    else:
        try:
            paths = git_files()
        except RuntimeError as exc:
            print(f"ERROR: {exc}", file=sys.stderr)
            return 2
    try:
        findings = scan_paths(paths)
    except OSError as exc:
        print(f"ERROR: cannot read: {exc}", file=sys.stderr)
        return 2
    for path, lineno, kind, text in findings:
        print(f"FAIL {path}:{lineno} [S001] {kind}: {text}")
    print(f"{len(findings)} finding(s) in {len(paths)} file(s)")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
