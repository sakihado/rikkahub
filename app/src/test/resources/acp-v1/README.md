# ACP v1 — synthetic tapes, not CLI captures

Replay in array order. Each `from` names the sender, `rpc` is one unwrapped JSON-RPC 2.0 frame;
`expected` describes observable semantics, not another RPC frame. IDs are directional and typed.
The test consumes every frame and checks the sequence independently of the expected values.

- A1: successful handshake, authentication required on session creation.
- A2 / A3: text chunks and interleaved thoughts.
- A4: repeated tool statuses and pending without a permission request.
- A5 / A6: allow or reject. A5 deliberately reuses numeric ID 2 in opposite directions;
  A6 uses a string ID. Kind is not an option ID. Refusal can end without text.
- A7: pending request cancelled, late text before original prompt completion, then a new prompt.
- A8-load: two identical history streams, three local comparison cases in `expected.localCases`.
  A8-no-load: a client without the advertised load capability must not issue `session/load`.

Run `./tools/fast-check.sh app --tests '*AcpFixtureTest'`. No process, network, permissions or
production backend involved. Phase 06 must additionally replay these through the real adapter
and assert actual UI state, no local dispatch, and idempotent recovery. Do not treat fixture
validation as a live compatibility claim. See `docs/refactoring/phase-06-acp-backend.md`.
