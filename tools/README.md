# Offline Verification Tools

Run the complete standalone offline verification suite (no device or network required):

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\verify.ps1 -SelfTest
```

If verifying a fresh build signed with an auto-generated local `debug.keystore` (such as on CI or a new clone), add `-AllowAnyCert`:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\verify.ps1 -SelfTest -AllowAnyCert
```

## Verification Matrix

| Category | Script | What It Verifies |
|---|---|---|
| Structural | `tools/doc-code-guard.ps1` | 19 MCP tools, 3 ChatGate hooks, 3 runtime gates, idempotency, 7 AbilityLab reflections, `onReady`/`textOf` (+ mutation selftest) |
| Structural | `tools/mcp-schema-guard.ps1` | All 19 `mdi_*` schemas, `required ⊆ properties`, call-site key/type checks, `docs/MCP-CONTRACT.md` sync (+ 5-mutation selftest) |
| Packaging | `tools/xposed-manifest-guard.ps1` | Package name, `xposedmodule`, `xposedminversion`, `assets/xposed_init` (+ mutation selftest) |
| Packaging | `tools/apk-package-guard.ps1` | `zipalign`, stored `resources.arsc`, package name, version `0.3`, `minSdkVersion >= 30` |
| Packaging | `tools/apk-signer-guard.ps1` | `apksigner verify`, v2/v3 signing scheme, signer DN (`CN=lead`), optional pinned SHA-256 |
| Security | `tools/public-safety-guard.ps1` | Zero secrets/API keys, zero hardcoded PINs, zero RFC1918 private IPs, zero hardcoded local user paths, plus optional local private deny-list (stored outside the public repo, default `<repo>/.git/amoo-safety-private.txt`, or `-PrivateListPath` / `AMOO_SAFETY_PRIVATE_LIST`) for private domains, device serials and personal terms |
| Core Logic | `harness-v03/run-v03-core.ps1` | 49 JVM assertions against real `Store`, `RouteThinkGate`, `ModelApi`, `KbStore`, `ChatRelay` |
| Hook Harness | `harness/run-gate-harness.ps1` | `AbilityGate` 35 assertions + 4 mutation tests |
| Hook Harness | `harness-chat/run-chat-harness.ps1` | `ChatGate` 14 assertions + 1 mutation test + `Store` key-drift check |
| Integration | `harness-chat/run-seam.ps1` | Real `ChatGate` base URL → local `coze-shim.py` HTTP/SSE streaming (14 assertions) |
| MCP Bridge | `harness-chat/run-mcp-shape.ps1`, `run-mcp-ability.ps1`, `run-mcp-demo.ps1` | JSON-RPC framing, malformed/concurrent frames, AIDL binder sessions, end-to-end demo (54 assertions) |
| Protocol | `tools/test-coze-shim.ps1`, `tools/test-coze-sse.ps1` | Coze HTTP endpoints & 7-frame SSE contract (23 assertions) |
| Device CLI | `tools/test-dev-check.ps1`, `tools/test-device-day.ps1`, `tools/test-shared-lib.ps1` | Read-only static mutation gate + fake-adb offline scenarios + subprocess capture library (64 assertions) |
