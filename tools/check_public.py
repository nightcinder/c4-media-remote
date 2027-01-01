#!/usr/bin/env python3
"""Reject private data in this public repository.

Usage:
  python3 tools/check_public.py [path ...]     (default: every git-tracked file)

Fails on private addresses (RFC 1918, CGNAT 100.64/10, link-local 169.254/16 and IPv6 unique local
fc00::/7), personal home paths and credential-looking strings. The RFC 5737 documentation ranges, loopback
and CIDR network ranges pass. UTF-8 and UTF-16 text is read, and of a symlink the target it names. The exit
status is 1 on any finding and 2 when git fails or a file cannot be read. File names are checked for
addresses and tokens.

Not read: the content of files with a binary suffix, submodules, UTF-32 and double percent-encoding. Passed:
home paths in file names, IPv6 link-local (fe80::/10), /home/ in a web address or in ui/home/ before a
source file, and any other path from the root that is glued to a word. Commit history is left to betterleaks,
which looks for secrets only.
"""
import argparse
import ipaddress
import os
import re
import subprocess
import sys
import urllib.parse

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
PRIVATE_IP6 = re.compile(r"(?<![0-9A-Za-z])f[cd][0-9a-f]{2}:[0-9a-f:]+", re.IGNORECASE)
# Whole hex groups right before a candidate. It is the tail of a longer address only if they start
# as a public, link-local or multicast address does, or with "::". Else they are a label ("db:").
IP6_HEAD = re.compile(
    r"(?<![0-9A-Za-z])(?:(?:[23][0-9a-f]{3}|fe[89ab][0-9a-f]|ff[0-9a-f]{2}):(?:[0-9a-f]{0,4}:)*|::(?:[0-9a-f]{0,4}:)*)$",
    re.IGNORECASE,
)
CIDR_SUFFIX = re.compile(r"/(\d{1,3})(?![0-9A-Za-z_/-]|\.[0-9A-Za-z])")
DOC_IP_PREFIXES = ("192.0.2.", "198.51.100.", "203.0.113.", "127.", "0.0.0.0")
# Every pattern sees the line as written and decoded (views()), so they only spell the plain forms.
# What may stand before a path from the root. Anything else makes it a part of a longer path or URL,
# except a compiler or linker flag, a file://localhost URL and the root user's folder under macOS's /var.
FROM_ROOT = (
    r"(?:(?<![A-Za-z0-9_.)}~\\-])|(?<=-I)|(?<=-L)|(?<=-F)|(?<=-isystem)|(?<=file://localhost)|(?<=/var))"
)
# With a drive letter, or from a bare backslash (no drive, and UNC shares).
WINDOWS_HOME = re.compile(r"(?:\b[A-Za-z]:[\\/]|\\)Users[\\/](\w[\w.-]*)", re.IGNORECASE)
# The same folder as Git Bash, WSL, Cygwin and Docker Desktop write it.
POSIX_DRIVE_HOME = re.compile(
    r"(?:/(?:mnt|cygdrive|host_mnt|run/desktop/mnt/host)/|(?<![A-Za-z0-9_.)}~-])/)[a-z]/Users/(\w[\w.-]*)",
    re.IGNORECASE,
)
UNIX_HOME = re.compile(
    r"(?:/home|(?:/System/Volumes/Data|/Volumes/[^/\\\"'\n]+|" + FROM_ROOT + r")/Users)/(\w[\w.-]*)"
)
# /home/ inside a web address is not a home folder, nor is the app's own ui/home/ source folder before a
# source file (ui/home/components/Card.kt). Nothing else about a path tells the two apart reliably.
WEB_ADDRESS = re.compile(r"https?://[^\s\"'<>?#=]*$", re.IGNORECASE)
SOURCE_FOLDER = re.compile(r"(?<![\w-])ui$")
SOURCE_REST = re.compile(r"[\w./-]*\.(?:kt|kts|java|xml|py|md|js|ts|tsx|jsx|html|css|png|svg|webp)(?![\w/-])")
WSL_UNC_HOME = re.compile(r"\\wsl(?:\.localhost|\$)\\[^\\]+\\home\\(\w[\w.-]*)", re.IGNORECASE)
# A home folder flattened into one directory name, as agent transcript folders are.
SLUG_HOME = re.compile(r"(?:\b[A-Za-z]--Users|(?<![\w-])-(?:home|Users))-(\w+)")
ROOT_HOME = re.compile(FROM_ROOT + r"/(?:root)(?:/[A-Za-z0-9._-]+|(?![A-Za-z0-9_.-]))")
ALLOWED_USERS = {"user", "users", "example", "runner", "public"}
# "Public" is a placeholder; "User Smith" at the end of a path is somebody's name.
SECOND_NAME = re.compile(r" [A-Z][\w.-]*(?=[\\/\"']|$)")
TOKEN = re.compile(
    r"(?<![A-Za-z0-9])(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|pcp_board_[A-Za-z0-9]{20,}|"
    r"sk-[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16})(?![A-Za-z0-9])|-----BEGIN [A-Z ]*PRIVATE KEY-----"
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
        # A misaligned view can lose the first character of a match; _whole() drops that one.
        found = [(kind, text) for view in views for _, kind, text in scan_text(view)]
        findings.extend((lineno, kind, text) for kind, text in _whole(found))
    return findings


def _whole(found):
    """One of each (kind, text), without those that are only a part of another."""
    found = dict.fromkeys(found)
    return [(kind, text) for kind, text in found if not any(text != other and text in other for _, other in found)]


def views(line):
    """The line as written, decoded, and with written line breaks and tabs as tabs.

    The last one frees a value that follows a written "\\n"; the one before keeps names such as "\\tom".
    A tab, not a space, so that the word after a written "\\n" is not read as a second name.
    """
    plain = re.sub(r"\\+", r"\\", urllib.parse.unquote(line)).replace("\\:", ":").replace("\\/", "/")
    return dict.fromkeys((line, plain, re.sub(r"\\[nrt]", "\t", plain)))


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
        for kind, match in _whole(found for view in views(line) for found in _scan_line(view)):
            yield lineno, kind, match


def _allowed(match, windows=False):
    # A sentence's period or dash is not a part of the name.
    if match.group(1).rstrip(".-").lower() not in ALLOWED_USERS:
        return False
    # Only Windows names commonly hold a space; after a Linux path the next word is an argument.
    return not (windows and SECOND_NAME.match(match.string, match.end()))


def _scan_line(line):
    """Yield (kind, matched text) for one view of a line."""
    for m in PRIVATE_IP.finditer(line):
        ip = m.group(0)
        if not ip.startswith(DOC_IP_PREFIXES) and not _is_cidr_network(line, m):
            yield "private IPv4 address", ip
    for m in PRIVATE_IP6.finditer(line):
        ip = m.group(0)
        # A colon of the sentence around it is not part of the address.
        if ip.endswith(":") and not ip.endswith("::"):
            ip = ip[:-1]
        head = IP6_HEAD.search(line[:m.start()])
        # ":2048:" is a line number, as grep writes it, although an address could start so.
        numbered = head and head.group(0)[:-1].isdigit() and line[: head.start()].endswith(":")
        if head and not numbered and _is_ip6(head.group(0) + ip):
            continue
        if _is_ip6(ip) and not _is_cidr_network(line, m):
            yield "private IPv6 address", ip
    win_spans = []
    for m in WINDOWS_HOME.finditer(line):
        win_spans.append(m.span())
        if not _allowed(m, windows=True):
            yield "personal Windows home path", m.group(0)
    for m in POSIX_DRIVE_HOME.finditer(line):
        if not _allowed(m, windows=True):
            yield "personal Windows home path", m.group(0)
    for m in WSL_UNC_HOME.finditer(line):
        if not _allowed(m):
            yield "personal Windows home path", m.group(0)
    for m in SLUG_HOME.finditer(line):
        if not _allowed(m):
            yield "personal home path", m.group(0)
    for m in UNIX_HOME.finditer(line):
        if any(ws <= m.start() and m.end() <= we for ws, we in win_spans) or _allowed(m):
            continue
        if m.group(0).startswith("/home/"):
            before = line[:m.start()]
            if WEB_ADDRESS.search(before):
                continue
            if SOURCE_FOLDER.search(before) and SOURCE_REST.match(line, m.start(1)):
                continue
        yield "personal home path", m.group(0)
    for m in ROOT_HOME.finditer(line):
        # Skip XML/HTML closing tags like </root>.
        if (
            m.group(0) == "/" + "root"
            and m.start() > 0
            and line[m.start() - 1] == "<"
            and line[m.end():m.end() + 1] == ">"
        ):
            continue
        yield "personal home path", m.group(0)
    for m in TOKEN.finditer(line):
        yield "credential-like token", m.group(0)[:8] + "..."


def git_files():
    """Every tracked file of the whole repository, as paths from the current folder.

    A submodule is left out: only its commit ID is in this repository.
    """
    try:
        r = subprocess.run(["git", "ls-files", "-s", "-z", "--", ":/"], capture_output=True)
    except OSError as exc:
        raise RuntimeError(f"git ls-files failed: {exc}") from exc
    if r.returncode != 0:
        detail = r.stderr.decode("utf-8", "replace").strip()
        msg = f"git ls-files failed (exit {r.returncode})"
        if detail:
            msg += f": {detail}"
        raise RuntimeError(msg)
    # "<mode> <object> <stage>\t<path>"; a file in a merge conflict is listed once per stage.
    entries = (entry.split(b"\t", 1) for entry in r.stdout.split(b"\0") if entry)
    files = list(dict.fromkeys(os.fsdecode(path) for meta, path in entries if not meta.startswith(b"160000 ")))
    if not files:
        raise RuntimeError("git ls-files returned no tracked files")
    return files


def scan_paths(paths):
    """Return the findings in the files. Raise OSError for a path that cannot be read."""
    findings = []
    for path in paths:
        # A file's name is published too. Line 0 stands for the name.
        findings.extend(
            (path, 0, kind, text)
            for _, kind, text in scan_text(path)
            if kind.endswith("address") or kind.startswith("credential")
        )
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


def _redact(text):
    """Cut tokens short: the log is public and outlives the file.

    An encoded token is shown decoded, from the most decoded view that holds one, and cut.
    """
    holding = [view for view in views(text) if TOKEN.search(view)]
    return TOKEN.sub(lambda m: m.group(0)[:8] + "...", holding[-1]) if holding else text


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
        print(f"ERROR: cannot read: {_redact(str(exc))}", file=sys.stderr)
        return 2
    for path, lineno, kind, text in findings:
        print(f"FAIL {_redact(path)}:{lineno} [S001] {kind}: {_redact(text)}")
    print(f"{len(findings)} finding(s) in {len(paths)} file(s)")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
