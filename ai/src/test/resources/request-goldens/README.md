# Provider request goldens

Five synthetic request-body baselines for `ProviderRequestGoldenTest`, taken from the real
builders at `7a62359d` (production sources unchanged). Run `./tools/fast-check.sh ai`.
These are not response traces, credentials, HTTP headers or live traffic. No user data.

- Chat Completions: inline image, call and tool role.
- Responses: no plaintext copy of sealed reasoning, server tool, local call/output and cache key.
- generateContent: resolved PDF reference, same-origin signature and function result.
- Interactions: distinct thought and function signatures, stateless steps.
- Claude: signed thought, tool_use/result and cache breakpoints.

The test compares parsed JSON including ordered arrays, nulls, names, IDs and nested argument
strings. It does not compare object key order or HTTP bytes. The builders are invoked before
Android logging, not via the network. Incidental message timestamps and UUIDs do not appear
in the body. Review the diff against intended protocol changes before manually editing an
expected file; never update expected data during a normal run. Keep the account adapters,
proxy/Vertex compatibility and response trace tests alongside this suite.
