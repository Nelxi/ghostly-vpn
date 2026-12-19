# Adaptive native Xray route groups

Pure server-side transformation of an already authorized subscription. It emits complete Xray configurations understood by Ghostly and Happ. Endpoint inventory and account credentials are supplied privately by the operator and must never be committed.

Run offline checks: `python -m unittest discover -s tools/adaptive_routes -p "test_*.py"`.

The upstream serializer supplies `meta.routeAuto`, and `meta.routeNode` / `meta.sourceTag` on each original regular row. The production entry point is `build_individual(profiles, topology)`: only global Auto balances paths. Manual servers remain the original single proxies with a route prefix; one direct FI Vision server is added. Credentials, transport security, DNS rules and LTE/reserve tiers remain intact. Run it **after** existing account, device, entitlement and quota checks. Do not silently fall back to another country on transformation errors.

The private topology has version 1, an HTTPS probe URL, approved `moscow` entries (id, address, failure_domain), a `nodes` map (direct_address, direct_hysteria_port, failure_domain) and ordered `rows` (id, node, mode, label). Direct mode is permitted only for FI. Both Moscow IPs can share a failure domain: they are different paths to one host and share its bandwidth limit.

Native Auto compares all ordinary candidates without country/protocol weights; existing LTE and reserve fallback tiers remain. Manual rows are never converted into Auto groups. Their original names and assigned endpoints are retained, with a cosmetic prefix. The added direct FI contains no Moscow endpoint. Normal P2P remains on ordinary exits, while LTE is excluded from the P2P fallback. `build()` is the lower-level grouped experiment and is not the manual-list production entry point.

Selection runs on the actual device using native HTTPS observations (delay, variation and failed probes). This implementation does **not** measure Mbps and does not claim to find the highest-throughput path. The earlier experimental scorer remains separate; its former 12 Mbps cap was removed in the private QA package.

Server-list reordering in Happ is a separate application capability; these configs do not control its outer list. Provider-managed ping sorting requires an actual registered Happ Provider ID. Never synthesize one. Ghostly's matching UI change groups handshake labels by the exit flag; the Auto preview accepts only the exact owned HTTPS health URL and permits a terminal blackhole, never a direct-network fallback.

Use a bounded diagnostic account first. Verify every physical candidate's egress IP and every full configuration, including a failed ingress and all paths failed, before expanding enrollment. A native-core test does not constitute a Happ UI import test.
