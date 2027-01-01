"""Regression tests for tools/check_public.py.

Run: python3 -m unittest -v tools/test_check_public.py
"""
import contextlib
import io
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import check_public  # noqa: E402
from check_public import scan_text  # noqa: E402


def kinds(text):
    return [kind for _, kind, _ in scan_text(text)]


class PublicDataTests(unittest.TestCase):
    def test_private_ipv4_fails(self):
        # Split literals so this test file does not itself trip the repo scan.
        self.assertIn("private IPv4 address", kinds("host 192.168." + "1.20"))
        self.assertIn("private IPv4 address", kinds("host 10.1." + "2.3"))
        self.assertIn("private IPv4 address", kinds("host 172.20." + "0.9"))

    def test_private_ipv4_url_fails(self):
        cases = [
            "http://192.168." + "1.20/path",
            "http://192.168." + "1.0/24",
            "https://user@10.0." + "0.0/8",
            "192.168." + "1.0/path",
            "192.168." + "1.0/24/api",
        ]
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertIn("private IPv4 address", kinds(sample))

    def test_private_ipv4_host_prefix_fails(self):
        cases = [
            "inet 192.168." + "7.42/24",
            "host 192.168." + "7.42/32",
        ]
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertIn("private IPv4 address", kinds(sample))

    def test_documentation_and_loopback_pass(self):
        self.assertEqual(kinds("host 192.0.2.10"), [])
        self.assertEqual(kinds("host 198.51.100.20"), [])
        self.assertEqual(kinds("host 127.0.0.1"), [])
        self.assertEqual(kinds("network 10.0.0.0/8"), [])
        self.assertEqual(kinds("network 192.168.1.0/24"), [])
        self.assertEqual(kinds("subnet 172.16.0.0/12."), [])

    def test_personal_paths_fail(self):
        unix_cases = (
            "/home/" + "alice/config.json",
            "/var/home/" + "alice/x",
            "/export/home/" + "bob",
            "/mnt/data/home/" + "alice",
            "~/home/" + "alice",
        )
        for sample in unix_cases:
            with self.subTest(sample=sample):
                self.assertIn("personal home path", kinds(sample))
        self.assertIn("personal Windows home path", kinds(r"C:\Users" + r"\Alice\file.txt"))

    def test_forward_slash_windows_home_fails(self):
        self.assertEqual(
            kinds("C:/Users" + "/Alice/file.txt"),
            ["personal Windows home path"],
        )

    def test_git_bash_and_wsl_windows_home_fails(self):
        cases = (
            "/c/" + "Users/alice/file.txt",
            "/mnt/c/" + "Users/alice/file.txt",
            "/mnt/d/" + "users/alice",
            "file:///c/" + "Users/alice",
            "cd ${WSL}/mnt/c/" + "Users/alice",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), ["personal Windows home path"])

    def test_escaped_windows_home_fails(self):
        two = "\\" * 2
        four = "\\" * 4
        cases = (
            "C:" + two + "Users" + two + "alice",
            "C:" + four + "Users" + four + "alice",
            "C:\\/" + "Users\\/alice",
            "C\\:" + two + "Users" + two + "alice",
            "log:\\nC:" + two + "Users" + two + "alice",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), ["personal Windows home path"])

    def test_new_path_forms_keep_placeholders(self):
        self.assertEqual(kinds("/c/Users/<user>/file.txt"), [])
        self.assertEqual(kinds("/mnt/c/Users/Public/file.txt"), [])
        self.assertEqual(kinds("C:" + "\\" * 4 + "Users" + "\\" * 4 + "<user>"), [])
        self.assertEqual(kinds("https://api.example.com/v/users/alice"), [])

    def scan_bytes(self, data, name="sample.txt"):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, name)
            with open(path, "wb") as fh:
                fh.write(data)
            return [(line, kind) for _, line, kind, _ in check_public.scan_paths([path])]

    def test_utf16_file_fails(self):
        text = "first line\r\nC:\\Users" + "\\alice\\file.txt\r\n"
        expected = [(2, "personal Windows home path")]
        cases = {
            "LE with BOM": b"\xff\xfe" + text.encode("utf-16-le"),
            "BE with BOM": b"\xfe\xff" + text.encode("utf-16-be"),
            "LE without BOM": text.encode("utf-16-le"),
            "BE without BOM": text.encode("utf-16-be"),
        }
        for label, data in cases.items():
            with self.subTest(label=label):
                self.assertEqual(self.scan_bytes(data), expected)

    def test_utf16_appended_to_utf8_fails(self):
        head = b"plain text\n" * 1000
        path = "/home/" + "alice"
        tail = ("\n" + path + "\n").encode("utf-16-le")
        for data in (head + tail, head + b"x" + tail):
            with self.subTest(size=len(data)):
                self.assertEqual(self.scan_bytes(data), [(1002, "personal home path")])
        # No newline before it, odd offset, path first.
        self.assertEqual(self.scan_bytes(b"abc" + path.encode("utf-16-le")), [(1, "personal home path")])

    def test_utf8_next_to_nul_or_utf16_fails(self):
        line = ("see /home/" + "alice\n").encode("ascii")
        cases = {
            "stray NUL first": b"\x00\x01\n" + line,
            "UTF-8 after UTF-16": "first\n".encode("utf-16") + line,
        }
        for label, data in cases.items():
            with self.subTest(label=label):
                self.assertEqual(self.scan_bytes(data), [(2, "personal home path")])

    def test_utf16_without_final_newline_keeps_whole_names(self):
        placeholders = ("home=/home/" + "user", "C:\\Users" + "\\Public", "-home-" + "user")
        for encoding in ("utf-16-le", "utf-16-be"):
            for head in (b"", b"x", b"plain\n", b"plain\nx"):
                for text in placeholders:
                    with self.subTest(encoding=encoding, head=head, text=text):
                        self.assertEqual(self.scan_bytes(head + text.encode(encoding)), [])
                with self.subTest(encoding=encoding, head=head, text="real name"):
                    data = head + ("see /home/" + "alice").encode(encoding)
                    found = [(kind, match) for _, kind, match in check_public.scan_data(data)]
                    self.assertEqual(found, [("personal home path", "/home/" + "alice")])

    def test_slug_ending_at_the_name_fails(self):
        for sample in ("projects/-" + "home-alice", "C--" + "Users-alice"):
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), ["personal home path"])

    def test_binary_suffix_passes(self):
        self.assertEqual(self.scan_bytes(("/home/" + "alice").encode("utf-16-le"), "image.png"), [])

    def test_escaped_and_encoded_posix_paths_fail(self):
        home = "home/" + "alice"
        users = "Users/" + "alice"
        cases = (
            "\\/c\\/" + "Users\\/alice",
            "\\/mnt\\/c\\/" + "Users\\/alice",
            "\\/home\\/" + "alice",
            "\\/Users\\/" + "alice",
            "a\\n/c/" + users,
            "a\\r/" + users,
            "a\\t/" + users,
            "/cygdrive/c/" + users,
            "/host_mnt/c/" + users,
            "/run/desktop/mnt/host/c/" + users,
            "/System/Volumes/Data/" + users,
            "file:///c%3A/" + users,
            "%2F" + home,
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(len(kinds(sample)), 1)

    def test_other_spellings_fail(self):
        bs = "\\"
        cases = (
            "HOMEPATH=" + bs + "Users" + bs + "alice",
            bs * 2 + "host" + bs + "Users" + bs + "alice",
            bs * 2 + "wsl.localhost" + bs + "Ubuntu" + bs + "home" + bs + "alice",
            bs * 2 + "wsl$" + bs + "Ubuntu" + bs + "home" + bs + "alice",
            "C--" + "Users-alice-repo",
            "projects/-" + "home-alice-repo",
            "/home/" + "Émile",
            "/Users/" + "łukasz",
            "C:" + bs + "Users" + bs + "Émile",
            "/c/" + "Users/łukasz",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(len(kinds(sample)), 1)
        self.assertEqual(kinds("smart-home-assistant-repo and --home-dir-x"), [])
        self.assertEqual(kinds("<\\/root>"), [])

    def test_macos_home_fails(self):
        self.assertIn("personal home path", kinds("/Users/" + "alice/config.json"))

    def test_root_home_fails(self):
        cases = (
            "/" + "root/.ssh/id_rsa",
            "cd /" + "root",
            'homePath = "/' + 'root"',
            "cat </" + "root",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertIn("personal home path", kinds(sample))

    def test_placeholder_paths_pass(self):
        self.assertEqual(kinds("/home/user/config.json"), [])
        self.assertEqual(kinds("/home/$USER/config.json"), [])
        self.assertEqual(kinds("/Users/user/config.json"), [])
        self.assertEqual(kinds("/Users/$USER/config.json"), [])
        self.assertEqual(kinds("/Users/<user>/config.json"), [])
        self.assertEqual(kinds("https://api.example.com/Users/alice"), [])
        self.assertEqual(kinds("$HOME/config.json"), [])
        self.assertEqual(kinds(r"C:\Users\<user>\file.txt"), [])
        self.assertEqual(kinds(r"C:\Users\Public\file.txt"), [])
        self.assertEqual(kinds("C:/Users/<user>/file.txt"), [])
        self.assertEqual(kinds("C:/Users/Public/file.txt"), [])
        self.assertEqual(kinds('ROOT="${BUILD_DIR}/root"'), [])
        self.assertEqual(kinds("root/root"), [])
        self.assertEqual(kinds("/rootfs/etc"), [])
        self.assertEqual(kinds('<root status_code="200"></root>'), [])

    def test_credentials_fail(self):
        self.assertIn("credential-like token", kinds("token ghp_" + "a" * 30))
        self.assertIn("credential-like token", kinds("AKIA" + "A" * 16))
        self.assertIn("credential-like token", kinds("-----BEGIN " + "RSA PRIVATE KEY-----"))

    def test_normal_text_passes(self):
        self.assertEqual(kinds("The bridge listens on port 8788 and returns JSON."), [])

    def test_git_files_fails_closed_on_error_and_empty(self):
        failed = subprocess.CompletedProcess(
            ["git", "ls-files", "-z"],
            128,
            stdout=b"",
            stderr=b"fatal: not a git repository\n",
        )
        with mock.patch.object(check_public.subprocess, "run", return_value=failed):
            with self.assertRaises(RuntimeError):
                check_public.git_files()
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = check_public.main([])
            self.assertEqual(rc, 2)
            self.assertIn("git ls-files", err.getvalue())

        empty = subprocess.CompletedProcess(
            ["git", "ls-files", "-z"],
            0,
            stdout=b"",
            stderr=b"",
        )
        with mock.patch.object(check_public.subprocess, "run", return_value=empty):
            with self.assertRaises(RuntimeError):
                check_public.git_files()
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = check_public.main([])
            self.assertEqual(rc, 2)
            self.assertIn("no tracked files", err.getvalue())

        with mock.patch.object(check_public.subprocess, "run", side_effect=FileNotFoundError("git")):
            with self.assertRaises(RuntimeError):
                check_public.git_files()
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = check_public.main([])
            self.assertEqual(rc, 2)
            self.assertIn("git ls-files", err.getvalue())

    def test_other_private_ranges_fail(self):
        cases = (
            "tailnet 100.64." + "0.1",
            "tailnet 100.127." + "255.254",
            "auto 169.254." + "3.4",
            "ula fd12:" + "3456:789a::1",
            "ula FC00:" + ":1",
            "http://[fd7a:" + "115c:a1e0::53]:80/",
            "the host is fd12:" + "3456::7:",
            "host fd12:" + "3456::7/64",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(len(kinds(sample)), 1)

    def test_address_next_to_underscore_fails(self):
        for sample in ("host_192.168." + "1.20", "10.1." + "2.3_backup"):
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), ["private IPv4 address"])

    def test_public_addresses_and_ranges_pass(self):
        cases = (
            "100.63.0.1 and 100.128.0.1",
            "version 10.1.2 and v10.1.2.3",
            "range 100.64.0.0/10 and 169.254.0.0/16",
            "range fc00::/7 and fd00::/8",
            "documentation 2001:db8::1, loopback ::1",
            "fingerprint FD:12:34:56:78:9A",
            "fdab:cdef is not an address",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), [])

    def test_macos_volume_home_fails(self):
        for sample in ("/Volumes/HD/" + "Users/alice", "/Volumes/Macintosh HD/" + "Users/alice"):
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), ["personal home path"])

    def test_encoded_escaped_and_labelled_values_fail(self):
        ip4 = "192.168." + "1.20"
        ula = "fd12:" + "3456:789a::1"
        token = "ghp_" + "a" * 30
        cases = (
            "http%3A%2F%2F" + ip4,
            "q=%20" + ip4,
            "log:\\n" + ip4,
            "a\\t" + ip4,
            "addr:" + ula,
            "node:" + ula,
            "host=%5B" + ula,
            "x\\n" + ula,
            "token%3D" + token,
            "x\\n" + token,
            "key_" + token,
            token + "_old",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(len(kinds(sample)), 1)
        # The tail of a public address is not a private one.
        self.assertEqual(kinds("2001:db8:fd00::1 and ::fd00:1"), [])

    def test_hex_labels_do_not_hide_an_address(self):
        ula = "fd12:" + "3456::1"
        for label in ("db:", "cafe:", "Main.kt:12:", "Main.kt:2048:", "(x):12:", "dead:beef:"):
            with self.subTest(label=label):
                self.assertEqual(kinds(label + ula), ["private IPv6 address"])
        self.assertEqual(kinds("fe80::fd12:1 and 2001:db8::fd00:1"), [])

    def test_relative_source_paths_pass_but_home_folders_do_not(self):
        home = "home/"
        for prefix in ("", "see ../", ".../", "$ROOT/app/"):
            sample = prefix + "ui/" + home + "components/Card.kt."
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), [])
        cases = (
            "/" + home + "alice/project/main.py",
            "/mnt/data/" + home + "alice/x.py",
            "~/" + home + "alice/x.py",
            "host:/" + home + "alice/x.py",
            "${ROOT}/" + home + "alice/x.py",
            "ui/" + home + "alice/notes.txt",
            "/mnt/Old Laptop/" + home + "alice/notes.md",
            "/srv/me@box/" + home + "alice/x.py",
            "/srv/a+b/" + home + "alice/x.py",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), ["personal home path"])

    def test_file_name_is_checked(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "backup_192.168." + "1.20.txt")
            with open(path, "w") as fh:
                fh.write("fine\n")
            found = [(line, kind) for _, line, kind, _ in check_public.scan_paths([path])]
            self.assertEqual(found, [(0, "private IPv4 address")])

    def test_token_in_a_file_name_is_not_printed(self):
        token = "ghp_" + "a" * 30
        two = "AKIA" + "B" * 16 + "%41 key%20" + token
        for name in (token, "key%20" + token, "key%3D" + token, "x\\n" + token, "ghp%5F" + "a" * 30, two):
            with tempfile.TemporaryDirectory() as tmp:
                path = os.path.join(tmp, name)
                with open(path, "w") as fh:
                    fh.write("host 192.168." + "1.20\n")
                for argv, status in (([path], 1), ([os.path.join(path, "missing")], 2)):
                    with self.subTest(name=name, status=status):
                        rc, output = self.run_main(argv)
                        self.assertEqual(rc, status)
                        self.assertNotIn("a" * 30, output)
                        self.assertNotIn("B" * 16, output)

    def test_paths_after_flags_and_second_names_fail(self):
        cases = (
            "-I/" + "Users/alice/include",
            "-L/" + "Users/alice/lib",
            "-I/" + "root/include",
            "file://localhost/" + "Users/alice",
            "/var/" + "root/x",
            "C:\\" + "Users\\User Smith",
            "C:\\" + "Users\\User Smith\\x",
            "C:" + "\\" * 2 + "Users" + "\\" * 2 + "User Smith",
            "file:///C:/" + "Users/User%20Smith/x",
            "/mnt/c/" + "Users/User Smith",
            "https://h/?path=/" + "home/alice",
            "see /" + "home/john.smith.",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(len(kinds(sample)), 1)

    def test_harmless_text_passes(self):
        cases = (
            "under /" + "home/user.",
            "in /" + "home/runner.",
            "C:\\" + "Users\\Public.",
            "see C:\\" + "Users\\Public for it",
            "ui/" + "home/HomeScreen.kt",
            "https://developer.android.com/" + "home/index",
            "https://example.com/my-api/" + "Users/alice",
            "saved under /" + "home/user\\nDone",
            "C:\\" + "Users\\Public\\nDone",
            "C:" + "\\" * 2 + "Users" + "\\" * 2 + "Public\\tDone",
            "/c/" + "Users/Public\\nDone",
            "ls /" + "home/user README.md",
        )
        for sample in cases:
            with self.subTest(sample=sample):
                self.assertEqual(kinds(sample), [])

    def test_submodule_is_left_out(self):
        listed = subprocess.CompletedProcess(
            [], 0, stdout=b"160000 abc 0\tvendor/lib\x00100644 def 0\ta.txt\x00", stderr=b""
        )
        with mock.patch.object(check_public.subprocess, "run", return_value=listed):
            self.assertEqual(check_public.git_files(), ["a.txt"])

    def run_main(self, argv):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            rc = check_public.main(argv)
        return rc, out.getvalue() + err.getvalue()

    def test_exit_status_for_clean_finding_and_unreadable(self):
        with tempfile.TemporaryDirectory() as tmp:
            clean = os.path.join(tmp, "clean.txt")
            dirty = os.path.join(tmp, "dirty.txt")
            with open(clean, "w") as fh:
                fh.write("nothing here\n")
            with open(dirty, "w") as fh:
                fh.write("host 192.168." + "1.20\n")
            self.assertEqual(self.run_main([clean])[0], 0)
            self.assertEqual(self.run_main([clean, dirty])[0], 1)
            # A mistyped path, a mistyped binary and a folder were all read as clean.
            for missing in (os.path.join(tmp, "nope.txt"), os.path.join(tmp, "nope.png"), tmp):
                with self.subTest(path=missing):
                    rc, output = self.run_main([missing])
                    self.assertEqual(rc, 2)
                    self.assertIn("cannot read", output)

    def test_symlink_target_is_scanned(self):
        with tempfile.TemporaryDirectory() as tmp:
            # Dangling, and with a binary suffix: only the stored target name counts.
            link = os.path.join(tmp, "link.png")
            os.symlink("/home/" + "alice/photo", link)
            rc, output = self.run_main([link])
            self.assertEqual(rc, 1)
            self.assertIn("personal home path", output)

    def test_default_run_covers_the_repository_from_a_subfolder(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "init", "-q", tmp], check=True)
            os.mkdir(os.path.join(tmp, "sub"))
            for name, text in (("top.txt", "host 192.168." + "1.20\n"), ("sub/ok.txt", "fine\n")):
                with open(os.path.join(tmp, name), "w") as fh:
                    fh.write(text)
            subprocess.run(["git", "-C", tmp, "add", "."], check=True)
            before = os.getcwd()
            os.chdir(os.path.join(tmp, "sub"))
            try:
                rc, output = self.run_main([])
            finally:
                os.chdir(before)
            self.assertEqual(rc, 1)
            self.assertIn("top.txt:1", output)


if __name__ == "__main__":
    unittest.main()
