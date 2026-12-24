# Contributing

Bug reports and pull requests are welcome. For a large feature, open an issue first so
we can agree on the approach. Report vulnerabilities through the
[security policy](SECURITY.md) instead.

## Making a change

- Set up the build as described in the [README](README.md#build-from-source).
- [AGENTS.md](AGENTS.md) has the project's conventions, for people as well as coding
  agents, and the extra checks for native, database, and CI changes.
- Run `mise run check` before you push.
- If the change affects the terminal, SSH, or the native bridge, try it on a device or
  emulator and say in the pull request what you tested.
- You can use AI tools, as long as you understand the change and can answer questions
  about it.

## Pull requests

- Keep each one to a single change, and title it `<type>(<scope>): <description>`, such
  as `fix(ssh): …`. It becomes the commit message when the pull request is squashed.
- CI may wait for a maintainer's approval on your first pull requests. If a job fails for
  a reason that looks unrelated, leave a comment and we'll check it and rerun it.
- Review comments say which problems need fixing before the merge. If you're short on
  time, say so and a maintainer can finish the change.

Contributions are licensed under the project's [MIT license](LICENSE).
