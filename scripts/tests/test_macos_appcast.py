import base64
import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import macos_appcast as appcast


VERSION = "0.2.3"
NAME = "kleer-desktop-0.2.3-macos-arm64.dmg"
URL = "https://github.com/Robertg761/Kleer/releases/download/v0.2.3/" + NAME
XML = f"""<rss xmlns:sparkle="{appcast.SPARKLE[1:-1]}"><channel>
<sparkle:bundleIdentifier>app.kleer.desktop</sparkle:bundleIdentifier>
<item><sparkle:version>1.2.3</sparkle:version>
<sparkle:shortVersionString>0.2.3</sparkle:shortVersionString>
<sparkle:hardwareRequirements>arm64</sparkle:hardwareRequirements>
<enclosure url="{URL}" length="4" sparkle:edSignature="signature"/></item>
</channel></rss>"""


class MacAppcastTest(unittest.TestCase):
    def test_setup_refuses_overwrites_and_cleans_up_export_even_on_failure(self):
        # Exercise the setup script in isolation. Neither the real Keychain nor GitHub is involved.
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            pin = root / "scripts/kleer-macos.pub"
            pin.parent.mkdir()
            desktop = root / "desktop/scripts"
            desktop.mkdir(parents=True)
            setup = desktop / "setup-macos-updates.sh"
            shutil.copyfile(SCRIPTS.parent / "desktop/scripts" / setup.name, setup)

            def stub(path, source):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("#!/bin/bash\nset -e\n" + source)
                path.chmod(0o755)

            stub(desktop / "prepare-sparkle.sh", "exit 0")
            stub(root / "desktop/build/sparkle/distribution/bin/generate_keys", """
[[ "$1 $2" == "--account app.kleer.desktop" ]]
case "$3" in
  -p) echo "$SAMPLE_PUBLIC" ;;
  -x) printf '%s' "$SAMPLE_PRIVATE" > "$4" ;;
esac
""")
            stub(root / "gh", """
case "$1 $2" in
  "secret list") echo "$EXISTING" ;;
  "secret set")
    [[ "$3 $4 $5" == "KLEER_SPARKLE_PRIVATE_KEY --repo github.com/Robertg761/Kleer" ]]
    [[ "$(cat)" == "$SAMPLE_PRIVATE" ]]
    [[ "$FAIL" != 1 ]] || exit 8
    echo saved >> uploads ;;
  *) exit 2 ;;
esac
""")
            private = base64.b64encode(os.urandom(32)).decode()
            public = base64.b64encode(os.urandom(32)).decode()

            def invoke(**options):
                env = dict(PATH=f"{root}:/usr/bin:/bin", TMPDIR=temp, SAMPLE_PRIVATE=private,
                           SAMPLE_PUBLIC=public, **options)
                result = subprocess.run(["bash", setup], env=env, capture_output=True, text=True)
                self.assertNotIn(private, result.stderr + result.stdout)
                self.assertFalse(list(root.rglob("key")))
                return result.returncode

            self.assertNotEqual(invoke(EXISTING="KLEER_SPARKLE_PRIVATE_KEY"), 0)
            self.assertFalse(pin.exists())
            self.assertEqual(invoke(FAIL="1"), 8)
            self.assertFalse(pin.exists())
            self.assertEqual(invoke(), 0)
            self.assertEqual(pin.read_text().strip(), public)
            self.assertNotEqual(invoke(), 0)
            self.assertEqual((root / "uploads").read_text(), "saved\n")

    def test_valid_and_invalid_feeds(self):
        self.assertEqual(appcast.validate_feed(io.StringIO(XML), VERSION, URL, 4), "signature")
        for old, new in [("app.kleer.desktop", "org.other"), ("arm64", "x86_64"),
                         ("1.2.3", "1.2.2"), (">0.2.3<", ">0.2.2<"),
                         ('sparkle:edSignature="signature"', ''), ('length="4"', 'length="5"'),
                         (URL, "https://example.org/update.dmg"), ("</item>", "</item><item/>")]:
            with self.subTest(change=old), self.assertRaises(ValueError):
                appcast.validate_feed(io.StringIO(XML.replace(old, new)), VERSION, URL, 4)

    def test_missing_or_invalid_secret_stops_before_calling_signer(self):
        for secret in ["", "bad", base64.b64encode(bytes(31)).decode()]:
            with patch.dict(os.environ, KLEER_SPARKLE_PRIVATE_KEY=secret), patch.object(subprocess, "run") as run:
                with self.assertRaisesRegex(SystemExit, "KLEER_SPARKLE_PRIVATE_KEY"):
                    appcast.sign(VERSION)
                run.assert_not_called()

    def test_only_publish_after_both_signature_checks_pass(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            dmg = root / NAME
            dmg.write_bytes(b"file")
            (root / "unrelated.dmg").touch()
            secret = base64.b64encode(os.urandom(32))
            calls = []

            def signing_tool(command, input, check):
                self.assertEqual(input, secret)
                self.assertTrue(check)
                self.assertNotIn("KLEER_SPARKLE_PRIVATE_KEY", os.environ)
                self.assertNotIn(secret.decode(), str(command))
                calls.append(command[0].name)
                if command[0].name == "generate_appcast":
                    stage = command[-1]
                    self.assertEqual({p.name for p in stage.iterdir()}, {NAME, dmg.stem + ".md"})
                    (stage / "appcast.xml").write_text(XML)
                else:
                    self.assertIn("--verify", command)
                    if command[-1] == "signature":
                        self.assertEqual(command[-2], dmg)
                    else:
                        self.assertEqual(command[-1].name, "appcast.xml")
                    if len(calls) == fail_at:
                        raise subprocess.CalledProcessError(1, command)

            for fail_at in [2, 3, None]:
                calls.clear()
                with patch.dict(os.environ, KLEER_SPARKLE_PRIVATE_KEY=secret.decode()), \
                        patch.object(appcast, "RELEASE", root), patch.object(subprocess, "run", signing_tool):
                    if fail_at:
                        with self.assertRaises(subprocess.CalledProcessError):
                            appcast.sign(VERSION)
                        self.assertFalse((root / "appcast.xml").exists())
                    else:
                        appcast.sign(VERSION)
                        self.assertEqual(calls, ["generate_appcast", "sign_update", "sign_update"])
                        self.assertEqual((root / "appcast.xml").read_text(), XML)


if __name__ == "__main__":
    unittest.main()
