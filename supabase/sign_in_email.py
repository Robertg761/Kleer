"""Preview, check or apply Kleer's five hosted sign-in email settings (Python 3.11+)."""
import argparse
from getpass import getpass, GetPassWarning
from http.client import HTTPSConnection, HTTPException
import json
from pathlib import Path
import re
import tomllib
import warnings


# The project used by Kleer's clients. The local project_id and CLI link are unrelated.
PROJECT_REF = "pgxgnbynuyicdzpbfmlt"
ENDPOINT = f"/v1/projects/{PROJECT_REF}/config/auth"
ROOT = Path(__file__).resolve().parents[1]


def settings(root=ROOT):
    root = root.resolve()
    with (root / "supabase/config.toml").open("rb") as config:
        email = tomllib.load(config)["auth"]["email"]
    length = email["otp_length"]
    if type(length) is not int or length != 6:
        raise ValueError("Kleer requires six-digit sign-in codes.")

    templates = email["template"]
    shared = templates["confirmation"]
    if shared != templates["magic_link"]:
        raise ValueError("Both email paths must use the same subject and template.")
    path = (root / shared["content_path"]).resolve()
    if path.parent != root / "supabase/templates" or path.suffix != ".html":
        raise ValueError("Expected an HTML file in supabase/templates.")
    body = path.read_text(encoding="utf-8")
    subject = shared["subject"]
    if not isinstance(subject, str) or not subject.strip() or "\n" in subject or "\r" in subject:
        raise ValueError("Expected a single-line email subject.")
    if body.count("{{ .Token }}") != 1 or not re.search(r">\s*{{ \.Token }}\s*<", body):
        raise ValueError("Expected exactly one visible {{ .Token }} in the body.")
    other_text = subject + body.replace("{{ .Token }}", "")
    if re.search(r"{{|<a\b|href\s*=|https?://|localhost", other_text, re.I):
        raise ValueError("Remove links and other template variables from the sign-in email.")

    # Never forward the full local config, a hosted response or unrelated Auth settings.
    return {
        "mailer_otp_length": length,
        "mailer_subjects_confirmation": subject,
        "mailer_templates_confirmation_content": body,
        "mailer_subjects_magic_link": subject,
        "mailer_templates_magic_link_content": body,
    }


def hosted(expected, apply):
    with warnings.catch_warnings():
        warnings.simplefilter("error", GetPassWarning)  # Never fall back to echoing the token.
        token = getpass("Supabase Management API access token: ").strip()
    if not token:
        raise SystemExit("A Management API access token is required.")
    headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    # HTTPSConnection never follows redirects. The response can contain unrelated secrets.
    connection = HTTPSConnection("api.supabase.com", timeout=20)
    try:
        connection.request("PATCH" if apply else "GET", ENDPOINT,
                           body=json.dumps(expected) if apply else None, headers=headers)
        response = connection.getresponse()
        if response.status != 200:
            raise SystemExit(f"Supabase returned HTTP {response.status}. See supabase/README.md.")
        actual = json.load(response)
    finally:
        connection.close()
    if not isinstance(actual, dict):
        raise ValueError("Invalid Auth config response.")
    different = [key for key, value in expected.items() if actual.get(key) != value]
    if different:
        raise SystemExit("Hosted settings differ or are missing: " + ", ".join(different))
    print(f"All five sign-in email settings match for {PROJECT_REF}.")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", choices=[PROJECT_REF], help="compare the hosted settings")
    mode.add_argument("--apply", choices=[PROJECT_REF], help="patch and verify the hosted settings")
    args = parser.parse_args(argv)
    try:
        expected = settings()
    except (KeyError, OSError, TypeError, ValueError) as error:
        raise SystemExit(f"Invalid local sign-in email configuration: {error}") from None
    if not (args.check or args.apply):
        print(json.dumps(expected, indent=2))
        return
    try:
        hosted(expected, apply=bool(args.apply))
    except (GetPassWarning, EOFError):
        raise SystemExit("Use a terminal that can hide the access token.") from None
    except (OSError, HTTPException, ValueError):
        raise SystemExit("Could not verify hosted settings. Check the project in the Dashboard.") from None


if __name__ == "__main__":
    main()
