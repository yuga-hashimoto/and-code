# Security Policy

## Supported Versions

Security fixes are applied to the latest release on `main`:

| Version | Supported |
| ------- | --------- |
| Latest (`v1.2.x`) | Yes |
| Older releases | No |

## Reporting a Vulnerability

**Please do not open a public GitHub issue for security vulnerabilities.**

Instead, report vulnerabilities privately through [GitHub Security Advisories](https://github.com/yuga-hashimoto/and-code/security/advisories/new).

Please include as much of the following as possible:

- A clear description of the vulnerability and its potential impact
- Affected app version, Android version, and agent runtime (if applicable)
- Minimal steps to reproduce or a proof of concept
- Any suggested fix or mitigation (optional)

You can expect an initial acknowledgment within a few days, and we will coordinate disclosure and a patched release with you before publishing details.

## Security Model & Scope

For detailed information on how credentials, OAuth tokens, and network requests are handled, see [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md) and [PRIVACY.md](PRIVACY.md).

Key security boundaries to keep in mind:

- **PRoot is a compatibility layer, not a full security sandbox.** Full-access / bypass-permissions modes allow third-party CLIs to run commands and modify files without confirmation.
- **Opt-in agent control features** (such as Guest Browser control and the `and-code-android` device-control MCP server) are disabled by default and should only be enabled with trusted prompts and repositories.
- **Remote OpenCode connections** should only be used over LAN, Tailscale, or an HTTPS reverse proxy — never expose port `4096` directly to the public internet.
- **Upstream third-party CLIs** (OpenCode, Claude Code, Google Antigravity, OpenAI Codex) are unmodified upstream binaries; vulnerabilities in those upstream tools should be reported to their respective maintainers.
