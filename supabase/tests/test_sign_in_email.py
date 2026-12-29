from contextlib import redirect_stderr, redirect_stdout
import io
import json
from pathlib import Path
import shutil
import sys
import tempfile
import tomllib
import unittest
from unittest.mock import patch

SUPABASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SUPABASE))
import sign_in_email as email


class SignInEmailTest(unittest.TestCase):
    def setUp(self):
        self.prompt = self.enterContext(patch.object(email, "getpass", return_value="fake-token"))
        self.connect = self.enterContext(patch.object(email, "HTTPSConnection"))
        self.connection = self.connect.return_value
        self.response = self.connection.getresponse.return_value
        self.response.status = 200
        self.output = self.enterContext(redirect_stdout(io.StringIO()))

    def test_offline_preview_matches_both_local_paths_and_only_five_hosted_fields(self):
        config = tomllib.loads((SUPABASE / "config.toml").read_text())["auth"]
        self.assertIs(config["enable_signup"], True)
        local = config["email"]
        self.assertIs(local["enabled"], True)
        self.assertIs(local["enable_confirmations"], True)
        self.assertEqual(local["otp_length"], 6)
        self.assertEqual(local["otp_expiry"], 600)
        self.assertFalse(local.get("smtp", {}).get("enabled"))

        template = local["template"]["confirmation"]
        self.assertEqual(template, local["template"]["magic_link"])
        body = (SUPABASE.parent / template["content_path"]).read_text()
        self.assertIn("<h2>{{ .Token }}</h2>", body)
        self.assertNotRegex(body, r"(?i)https?://|href|<a\b|localhost|ConfirmationURL|TokenHash")
        email.main([])
        self.assertEqual(json.loads(self.output.getvalue()), {
            "mailer_otp_length": 6,
            "mailer_subjects_confirmation": "Your Kleer sign-in code",
            "mailer_templates_confirmation_content": body,
            "mailer_subjects_magic_link": "Your Kleer sign-in code",
            "mailer_templates_magic_link_content": body,
        })
        self.prompt.assert_not_called()
        self.connect.assert_not_called()

    def test_refuse_length_drift_split_templates_and_links(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        folder = root / "supabase"
        shutil.copytree(SUPABASE / "templates", folder / "templates")
        config = (SUPABASE / "config.toml").read_text()
        template = folder / "templates/sign-in-code.html"
        body = template.read_text()
        for bad_config, bad_body in [
            (config.replace("otp_length = 6", "otp_length = 8"), body),
            (config.replace("sign-in-code.html", "other.html", 1), body),
            (config.replace("templates/", "../"), body),
            (config.replace("Your Kleer sign-in code", "{{ .Token }}"), body),
            (config, body.replace("{{ .Token }}", "{{ .ConfirmationURL }}")),
            (config, body + "<p>{{ .TokenHash }}</p>"),
            (config, body + '<a href="http://localhost:3000">Confirm</a>'),
            (config, body + "<p>{{ .Token }}</p>"),
        ]:
            with self.subTest(config=bad_config, body=bad_body):
                (folder / "config.toml").write_text(bad_config)
                template.write_text(bad_body)
                with self.assertRaises(ValueError):
                    email.settings(root)

    def test_wrong_project_and_abbreviated_apply_fail_before_prompt_or_request(self):
        for args in [["--apply", "abcdefghijklmnopqrst"], ["--app", email.PROJECT_REF]]:
            with self.subTest(args=args), redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                email.main(args)
        self.prompt.assert_not_called()
        self.connect.assert_not_called()

    def test_no_request_without_a_hidden_prompt_and_token(self):
        self.prompt.side_effect = [email.GetPassWarning(), ""]
        for _ in range(2):
            with self.assertRaises(SystemExit):
                email.main(["--apply", email.PROJECT_REF])
        self.connect.assert_not_called()

    def test_apply_only_patches_kleer_and_checks_the_response(self):
        self.response.read.return_value = json.dumps({**email.settings(), "smtp_pass": "private"})
        email.main(["--apply", "pgxgnbynuyicdzpbfmlt"])
        self.connect.assert_called_once_with("api.supabase.com", timeout=20)
        self.connection.request.assert_called_once()
        request = self.connection.request.call_args
        self.assertEqual(request.args, ("PATCH", "/v1/projects/pgxgnbynuyicdzpbfmlt/config/auth"))
        self.assertEqual(json.loads(request.kwargs["body"]), email.settings())
        self.assertEqual(request.kwargs["headers"]["Authorization"], "Bearer fake-token")
        self.assertNotIn("private", self.output.getvalue())
        self.assertNotIn("fake-token", self.output.getvalue())

    def test_check_is_read_only_and_both_modes_report_only_mismatched_names(self):
        key = "mailer_templates_confirmation_content"
        self.response.read.return_value = json.dumps({**email.settings(), key: "private"})
        for mode in ["--check", "--apply"]:
            with self.subTest(mode=mode), self.assertRaises(SystemExit) as error:
                email.main([mode, email.PROJECT_REF])
            self.assertIn(key, str(error.exception))
            self.assertNotIn("private", str(error.exception))
            self.assertNotIn("private", self.output.getvalue())
        check, apply = self.connection.request.call_args_list
        self.assertEqual(check.args, ("GET", email.ENDPOINT))
        self.assertIsNone(check.kwargs["body"])
        self.assertEqual(apply.args[0], "PATCH")

    def test_api_failure_never_prints_the_response_or_follows_redirects(self):
        for status in [302, 402, 403]:
            self.response.status = status
            self.connection.reset_mock()
            with self.subTest(status=status), self.assertRaisesRegex(SystemExit, str(status)):
                email.main(["--apply", email.PROJECT_REF])
            self.response.read.assert_not_called()
            self.connection.request.assert_called_once()
            self.connection.close.assert_called_once()
