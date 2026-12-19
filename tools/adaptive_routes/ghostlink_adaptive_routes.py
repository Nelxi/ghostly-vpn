"""Device-side Xray route groups, generated only from an already admitted subscription.

No credentials, provider IDs, public endpoint inventory, or country heuristics live here.
The operator supplies exact endpoints and shared failure domains in the private topology.
"""
from __future__ import annotations

import copy
import ipaddress
import re


class RouteError(ValueError):
    pass


def _require(ok, message):
    if not ok:
        raise RouteError(message)


def _proxy(profile):
    return next((o for o in profile.get("outbounds", []) if o.get("tag") == "proxy"), None)


def _address(outbound, host, port=None):
    """Change the dial endpoint only: keep UUID, TLS/REALITY, SNI, path and UDP masks."""
    result = copy.deepcopy(outbound)
    settings = result.get("settings", {})
    protocol = result.get("protocol")
    if protocol == "vless":
        targets = settings.get("vnext", [])
        _require(len(targets) == 1, "Expected one VLESS endpoint")
        targets[0]["address"] = host
        if port is not None:
            targets[0]["port"] = port
    elif protocol == "hysteria":
        settings["address"] = host
        if port is not None:
            settings["port"] = port
    elif protocol == "socks":
        targets = settings.get("servers", [])
        _require(len(targets) == 1, "Expected one SOCKS endpoint")
        targets[0]["address"] = host
        if port is not None:
            targets[0]["port"] = port
    else:
        raise RouteError("Unsupported route transport")
    return result


def _rewrite_targets(value, balancer):
    if isinstance(value, dict):
        if value.get("outboundTag") == "proxy":
            del value["outboundTag"]
            value["balancerTag"] = balancer
        for child in list(value.values()):
            _rewrite_targets(child, balancer)
    elif isinstance(value, list):
        for child in value:
            _rewrite_targets(child, balancer)


def _strategy(stable=True):
    if not stable:
        return {"type": "leastPing"}
    # No geographic/protocol weights. Failures disqualify an unstable path.
    return {"type": "leastLoad", "settings": {"costs": [], "expected": 1,
            "maxRTT": "3s", "tolerance": 0.25}}


def _observer(tags, topology):
    return {"subjectSelector": tags, "pingConfig": {
        "destination": topology["probe_url"], "httpMethod": "GET",
        "interval": "60s", "sampling": 4, "timeout": "4s"}}


def _group(template, row, variants, topology):
    result = copy.deepcopy(template)
    primary = _proxy(result)
    _require(primary is not None, "Missing admitted primary outbound")
    result["outbounds"] = variants + [o for o in result["outbounds"] if o.get("tag") != "proxy"]
    _rewrite_targets(result["routing"].get("rules", []), "route-choice")
    result["outbounds"].append({"tag": "route-unavailable", "protocol": "blackhole"})
    result["routing"]["balancers"] = [{"tag": "route-choice", "selector": [o["tag"] for o in variants],
                                       "strategy": _strategy(), "fallbackTag": "route-unavailable"}]
    result.pop("observatory", None)
    result["burstObservatory"] = _observer([o["tag"] for o in variants], topology)
    result["remarks"] = row["label"]
    result["meta"] = dict(result.get("meta", {}), serverDescription=row["label"],
                          pool="reg", routeRow=row["id"], routeMode=row["mode"], routeNode=row["node"])
    # A hand-picked row is confined to its own ingress class, including when every path fails.
    return result


def _validate(topology):
    _require(topology.get("version") == 1, "Unknown route topology version")
    _require(str(topology.get("probe_url", "")).startswith("https://"), "HTTPS probe required")
    entries = topology.get("moscow", [])
    _require(1 <= len(entries) <= 4, "Invalid Moscow entry count")
    for entry in entries:
        ipaddress.ip_address(entry["address"])
        _require(re.fullmatch(r"[a-z0-9-]{1,32}", entry["id"]) is not None, "Invalid ingress ID")
        _require(bool(entry.get("failure_domain")), "Shared machine identity is required")
    _require(len({e["address"] for e in entries}) == len(entries), "Endpoint aliases are not separate paths")
    _require(len({e["id"] for e in entries}) == len(entries), "Duplicate ingress identity")
    rows = topology.get("rows", [])
    _require(rows and len(rows) <= 16, "Invalid row count")
    _require(len({r["id"] for r in rows}) == len(rows), "Duplicate row")
    for row in rows:
        _require(re.fullmatch(r"[a-z0-9-]{1,32}", row["id"]) is not None, "Invalid row ID")
        _require(row["node"] in topology["nodes"], "Unapproved exit")
        _require(row["mode"] in ("moscow", "direct"), "Unknown ingress class")
        _require(row["mode"] != "direct" or row["node"] == "fi", "Unapproved direct route")


def build(profiles, topology):
    """Return managed rows plus original LTE/reserves; never manufacture an account/profile.

    routeNode/sourceTag metadata comes from the operator's serializer, not a title/IP guess.
    All entitlement/device/quota checks must have completed before this pure transformation.
    """
    _validate(topology)
    profiles = copy.deepcopy(profiles)
    auto = next((p for p in profiles if p.get("meta", {}).get("routeAuto") is True), None)
    _require(auto is not None, "Unbound subscription: operator Auto metadata required")
    per_node = {}
    extras = []
    for profile in profiles:
        meta = profile.get("meta", {})
        if profile is auto:
            continue
        node = meta.get("routeNode")
        if meta.get("pool") == "reg" and node in topology["nodes"]:
            outbound = _proxy(profile)
            _require(outbound is not None, "Missing authorized proxy")
            source_tag = meta.get("sourceTag")
            _require(isinstance(source_tag, str) and source_tag, "Missing source binding")
            # The torrent row is an alternate label for the same XHTTP endpoint in standard mode.
            # Its ordinary counterpart already permits P2P; avoid multiplying identical probes.
            if source_tag.startswith("torrent-"):
                continue
            per_node.setdefault(node, []).append((profile, outbound))
        else:
            extras.append(profile)
    rows, route_outbounds, seen = [], [], set()
    for row in topology["rows"]:
        sources = per_node.get(row["node"], [])
        _require(sources, "Selected exit has no admitted routes")
        node = topology["nodes"][row["node"]]
        variants = []
        ingress = topology["moscow"] if row["mode"] == "moscow" else [
            {"id": "direct", "address": node["direct_address"], "failure_domain": node["failure_domain"]}]
        for entry in ingress:
            for profile, outbound in sources:
                source_tag = profile["meta"]["sourceTag"]
                transport = re.sub(r"[^a-z0-9-]", "-", source_tag)
                # Xray selectors match prefixes: a terminator prevents alias-prefix collisions.
                tag = "route-" + row["id"] + "-" + entry["id"] + "-" + transport + "~"
                _require(tag not in seen, "Duplicate physical route binding")
                seen.add(tag)
                port = node.get("direct_port") if row["mode"] == "direct" else None
                if outbound["protocol"] == "hysteria" and row["mode"] == "direct":
                    port = int(node["direct_hysteria_port"])
                ob = _address(outbound, entry["address"], port)
                ob["tag"] = tag
                ob.pop("meta", None)
                variants.append(ob)
        rows.append(_group(sources[0][0], row, variants, topology))
        route_outbounds.extend(variants)
    # Keep the original Auto's DNS, policy, split routing, LTE/reserve chain and service detours.
    # Replace geographic constraints only on the ordinary tiers.
    regular_tags = [o["tag"] for o in route_outbounds]
    reserved_tags = {o.get("tag") for o in auto["outbounds"]}
    _require(not (reserved_tags & set(regular_tags)), "Route tag collides with existing policy")
    auto["outbounds"] = route_outbounds + auto["outbounds"]
    balancers = {b["tag"]: b for b in auto["routing"].get("balancers", [])}
    _require(all(k in balancers for k in ("auto-balancer", "auto-speed", "auto-game", "auto-dns")), "Incomplete original policy")
    # Use the existing LTE tier instead of the previous country-restricted fallback tiers.
    tier = next((o["tag"] for o in auto["outbounds"] if o.get("protocol") == "loopback"
                 and o.get("settings", {}).get("inboundTag") == "route-auto-lte"), "route-unavailable")
    if tier == "route-unavailable" and tier not in reserved_tags:
        auto["outbounds"].append({"tag": tier, "protocol": "blackhole"})
    for name in ("auto-balancer", "auto-speed", "auto-game", "auto-dns"):
        balancers[name].update(selector=regular_tags, fallbackTag=tier,
                              strategy=_strategy(stable=name == "auto-balancer"))
    # P2P must not leak onto a public reserve/LTE if ordinary exits are unavailable.
    if "auto-torrent" in balancers:
        balancers["auto-torrent"].update(selector=regular_tags, strategy=_strategy(), fallbackTag="block")
    old_observer = auto.get("burstObservatory", {})
    # Old regular outbounds no longer participate. Probe only the candidates actually used
    # plus the original LTE/service/reserve tiers; avoid duplicate background traffic.
    old_regular = {p.get("meta", {}).get("sourceTag") for p in profiles
                   if p.get("meta", {}).get("pool") == "reg"}
    subjects = list(dict.fromkeys(regular_tags + [t for t in old_observer.get("subjectSelector", [])
                                                 if t not in old_regular]))
    auto["burstObservatory"] = _observer(subjects, topology)
    auto.pop("observatory", None)
    auto["meta"] = dict(auto.get("meta", {}), routeAuto=True, routeVersion=1)
    return [auto, *rows, *extras]


def build_individual(profiles, topology):
    """Keep every manual server a single proxy; only the global Auto balances paths."""
    grouped = build(profiles, topology)
    regular = [p for p in profiles if p.get("meta", {}).get("pool") == "reg"
               and p.get("meta", {}).get("routeNode") in topology["nodes"]]
    manual = []
    for row in topology["rows"]:
        sources = [p for p in regular if p["meta"]["routeNode"] == row["node"]]
        if row["mode"] == "direct":
            sources = [p for p in sources if p["meta"]["sourceTag"].startswith("vision-")]
            _require(len(sources) == 1, "Direct FI requires exactly one admitted Vision profile")
        for source in sources:
            p = copy.deepcopy(source)
            if row["mode"] == "direct":
                original = _proxy(p)
                direct = _address(original, topology["nodes"][row["node"]]["direct_address"],
                                  topology["nodes"][row["node"]].get("direct_port", 443))
                p["outbounds"] = [direct if o.get("tag") == "proxy" else o for o in p["outbounds"]]
                label = row["label"] + " Финляндия напрямую"
            else:
                label = "🇷🇺 🤝 " + p.get("remarks", "")
            p["remarks"] = label
            p["meta"] = dict(p.get("meta", {}), serverDescription=label, routeMode=row["mode"],
                             routeRow=row["id"] + ":" + p["meta"]["sourceTag"])
            _require(not p.get("routing", {}).get("balancers"), "Manual profiles must remain individual")
            manual.append(p)
    extras = [p for p in profiles if not p.get("meta", {}).get("routeAuto") and p not in regular]
    return [grouped[0], *manual, *copy.deepcopy(extras)]
