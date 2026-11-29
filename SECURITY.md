# Security Policy

## Reporting a vulnerability

**Please do not open a public issue for a security problem.**

Report privately through GitHub's [private vulnerability reporting][gh-advisory]
on this repository (*Security* → *Report a vulnerability*). If that is
unavailable, open a minimal issue that says only that you have a security report
and how to reach you, without the details.

[gh-advisory]: https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability

Please include:

- what the issue is and why it matters,
- the steps or input that reproduce it,
- the affected version or commit,
- any suggested fix, if you have one.

## What to expect

This is a volunteer-maintained project, so these are targets rather than
guarantees:

| Stage | Target |
|---|---|
| Acknowledge the report | 7 days |
| Initial assessment | 14 days |
| Fix or mitigation plan | 30 days |

You will be credited in the release notes unless you ask not to be.

## Supported versions

Only the latest release receives security fixes. There are no maintenance
branches.

## Scope

LongShot is an on-device screenshot stitcher. The most useful reports concern:

- **Data leakage** — anything that causes captured screenshots or stitched images
  to leave the device, or to be written somewhere the user did not choose.
- **Exported file integrity** — a crafted image or screenshot set that makes the
  app write outside the SAF destination the user picked, or produce output that
  is not the composed image.
- **Denial of service on the device** — inputs that crash the app or exhaust
  memory in a way the decode budget is meant to prevent.

### Out of scope

- **The content policy gate.** It is local and fail-open by design: a policy that
  is unavailable does not block the app. See "Privacy and legal use" in the
  README. A report that the gate can be bypassed locally is a documented
  behaviour, not a vulnerability.
- **Anything requiring a rooted device or a modified app.** If your device can
  read another app's private storage, that is the root, not this app.
- **Screenshots you chose to share.** What you capture and export is your
  responsibility; the app never uploads anything.
- **Missing hardening with no measurable impact**, such as a dependency being a
  few patch versions behind.

## Permissions

The app requests **no** permissions: no storage, no network, no notifications.
It cannot upload or read files it was not handed through the system picker. A
change that adds a permission would itself be a security review item.
