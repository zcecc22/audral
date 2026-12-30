# Security policy

## Reporting a vulnerability

Please report it privately, not in a public issue: on GitHub, open
[Report a vulnerability](https://github.com/zcecc22/audral/security/advisories/new). Say which
version you use, what an attacker needs and what they get. A way to reproduce it helps most.

Audral is maintained by one person, so there is no guaranteed response time. You will be credited in
the advisory unless you'd rather not be. There is no bounty.

A flaw in a library belongs with that project. Tell Audral too if it affects Audral.

## Which versions get fixes

Only the latest release. A fix is published as a new version, not backported.

## What counts

Audral keeps one secret, the password of a server you add. It is encrypted with a key that never leaves
the phone's Keystore and is sent only over HTTPS, only to that server. Anything that breaks this is a
vulnerability, and so is a server or file that makes Audral run code or read what it shouldn't.
