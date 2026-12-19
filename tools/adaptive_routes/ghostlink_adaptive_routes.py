"""Device-side Xray route groups, generated only from an already admitted subscription.

No credentials, provider IDs, public endpoint inventory, or country heuristics live here.
The operator supplies exact endpoints and shared failure domains in the private topology.
"""
from __future__ import annotations

import copy
import ipaddress
import base64
import json
import re
from urllib.parse import quote, urlencode, unquote, urlsplit


DIRECT_TRANSPORTS = {
    "vision-fi": ("Vision", "vless", "tcp"),
    "xh-fi": ("XHTTP", "vless", "xhttp"),
    "hy2-0": ("Hysteria2", "hysteria", "hysteria"),
    "fi-0": ("gRPC", "vless", "grpc"),
}
RELAY_PREFIX = "🇷🇺 🤝 "
_DECORATION = re.compile(r"[⚡🌀🔌🎭🥷🛡🚀🔀\ufe0f]")


def clean_title(title):
    return " ".join(_DECORATION.sub("", str(title)).split())


def _direct_candidate(profile, topology):
    meta = profile.get("meta") or {}
    entry = DIRECT_TRANSPORTS.get(meta.get("sourceTag"))
    ob = _proxy(profile)
    if meta.get("pool") != "reg" or meta.get("routeNode") != "fi" or not entry or not ob:
        return None
    label, proto, net = entry
    stream = ob.get("streamSettings") or {}
    if ob.get("protocol") != proto or stream.get("network") != net:
        return None
    security = stream.get("security")
    if proto == "vless" and security != "reality" or proto == "hysteria" and security != "tls":
        return None
    node = topology["nodes"]["fi"]
    port = node.get("direct_hysteria_port") if proto == "hysteria" else node.get("direct_port")
    if proto == "hysteria" and not port:
        return None
    return "🇫🇮 " + label, _address(ob, node["direct_address"], int(port) if port else None)


def direct_profiles(profiles, topology):
    if not any(r.get("node") == "fi" and r.get("mode") == "direct" for r in topology.get("rows", [])):
        return []
    found = {}
    for p in profiles:
        result = _direct_candidate(p, topology)
        if result is not None:
            tag = p["meta"]["sourceTag"]
            _require(tag not in found, "Duplicate admitted direct transport")
            found[tag] = (p, *result)
    return [found[tag] for tag in DIRECT_TRANSPORTS if tag in found]


def _hy2(out):
    st = out["streamSettings"]
    tls = st["tlsSettings"]
    opts = st["hysteriaSettings"]
    _require(not tls.get("allowInsecure"), "Unexpected insecure Hysteria profile")
    pin = tls.get("pinnedPeerCertSha256") or ""
    if isinstance(pin, list):
        _require(len(pin) <= 1, "Multiple certificate pins cannot be exported")
        pin = next(iter(pin), "")
    masks = [x for x in st.get("finalmask", {}).get("udp", []) if x.get("type") != "udphop"]
    _require(len(masks) <= 1 and all(x.get("type") == "salamander" for x in masks), "Unknown Hysteria filter")
    obfs = (masks[0].get("settings") or {}).get("password") if masks else None
    _require(not masks or bool(obfs), "Hysteria credential missing")
    return opts["auth"], tls, pin, obfs


def direct_uri(name, out):
    st = out["streamSettings"]
    if out["protocol"] == "hysteria":
        auth, tls, pin, obfs = _hy2(out)
        s = out["settings"]
        host, port = s["address"], s["port"]
        scheme, user = "hysteria2", quote(auth, safe="")
        query = {"sni": tls.get("serverName", ""), "alpn": ",".join(tls.get("alpn", [])), "insecure": "0"}
        if pin:
            query["pinSHA256"] = pin
        if obfs:
            query.update({"obfs": "salamander", "obfs-password": obfs})
    else:
        t = out["settings"]["vnext"][0]
        u = t["users"][0]
        host, port = t["address"], t["port"]
        scheme, user = "vless", quote(u["id"], safe="")
        net, reality = st["network"], st["realitySettings"]
        query = {"type": net, "security": "reality", "encryption": u.get("encryption", "none"),
                 "sni": reality["serverName"], "fp": reality["fingerprint"], "pbk": reality["publicKey"],
                 "sid": reality.get("shortId", ""), "spx": reality.get("spiderX", "")}
        if u.get("flow"):
            query["flow"] = u["flow"]
        if net == "xhttp":
            x = st["xhttpSettings"]
            for k in ("path", "host", "mode"):
                if x.get(k):
                    query[k] = x[k]
            if x.get("extra"):
                query["extra"] = json.dumps(x["extra"], separators=(",", ":"), ensure_ascii=False)
        elif net == "grpc":
            g = st["grpcSettings"]
            query.update({"serviceName": g.get("serviceName", ""), "authority": g.get("authority", ""),
                          "mode": "multi" if g.get("multiMode") else "gun"})
    host = f"[{host}]" if ":" in host else host
    return f"{scheme}://{user}@{host}:{port}?{urlencode(query, quote_via=quote)}#{quote(name, safe='')}"


def direct_mihomo(name, out):
    st = out["streamSettings"]
    if out["protocol"] == "hysteria":
        auth, tls, pin, obfs = _hy2(out)
        s = out["settings"]
        p = {"name": name, "type": "hysteria2", "server": s["address"], "port": s["port"],
             "password": auth, "sni": tls["serverName"], "alpn": tls.get("alpn", ["h3"]),
             "skip-cert-verify": False}
        if pin:
            hexpin = pin.replace(":", "")
            if re.fullmatch(r"[a-fA-F0-9]{64}", hexpin):
                p["fingerprint"] = hexpin.lower()
            else:
                raw_pin = base64.b64decode(pin, validate=True)
                _require(len(raw_pin) == 32, "Unexpected Hysteria pin encoding")
                p["fingerprint"] = raw_pin.hex()
        if obfs:
            p.update({"obfs": "salamander", "obfs-password": obfs})
        return p
    t = out["settings"]["vnext"][0]
    u = t["users"][0]
    net, reality = st["network"], st["realitySettings"]
    p = {"name": name, "type": "vless", "server": t["address"], "port": t["port"], "uuid": u["id"],
         "network": net, "udp": True, "tls": True, "servername": reality["serverName"],
         "client-fingerprint": reality["fingerprint"], "skip-cert-verify": False,
         "reality-opts": {"public-key": reality["publicKey"], "short-id": reality.get("shortId", "")}}
    if u.get("flow"):
        p["flow"] = u["flow"]
    if net == "grpc":
        g = st["grpcSettings"]
        p["grpc-opts"] = {"grpc-service-name": g.get("serviceName", "")}
    elif net == "xhttp":
        x = st["xhttpSettings"]
        p["alpn"] = ["h2"]
        p["xhttp-opts"] = {k: x[k] for k in ("path", "host", "mode") if x.get(k)}
    return p


def existing_label(title, host, relay_hosts):
    label = clean_title(title)
    if host in relay_hosts and "🤝" not in label and re.match(r"[🇦-🇿]{2}", label):
        label = RELAY_PREFIX + label
    return label


def rewrite_plain(body, direct, topology):
    relay = {r["address"] for r in topology.get("moscow", [])}
    rows, names = [], set()
    for line in body.splitlines():
        if line.startswith("#") or "://" not in line or "#" not in line:
            rows.append(line)
            continue
        endpoint, fragment = line.rsplit("#", 1)
        try:
            host = urlsplit(endpoint).hostname
        except ValueError:
            rows.append(line)
            continue
        label = existing_label(unquote(fragment), host, relay)
        names.add(label)
        rows.append(endpoint + "#" + quote(label, safe=""))
    direct_rows = [direct_uri(label, ob) for _, label, ob in direct if label not in names]
    # Keep header comments at the beginning, followed by direct and existing manual profiles.
    index = next((i for i, line in enumerate(rows) if line and not line.startswith("#")), len(rows))
    return "\n".join(rows[:index] + direct_rows + rows[index:]) + "\n"


def _clean_xray(profiles):
    for p in profiles:
        if isinstance(p.get("remarks"), str):
            p["remarks"] = clean_title(p["remarks"])
        meta = p.get("meta") or {}
        if isinstance(meta.get("serverDescription"), str):
            meta["serverDescription"] = clean_title(meta["serverDescription"])
    return profiles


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
                own_direct = _direct_candidate(profile, topology) if row["mode"] == "direct" else None
                if row["mode"] == "direct" and own_direct is None:
                    continue
                transport = re.sub(r"[^a-z0-9-]", "-", source_tag)
                # Xray selectors match prefixes: a terminator prevents alias-prefix collisions.
                tag = "route-" + row["id"] + "-" + entry["id"] + "-" + transport + "~"
                _require(tag not in seen, "Duplicate physical route binding")
                seen.add(tag)
                ob = own_direct[1] if own_direct else _address(outbound, entry["address"])
                ob["tag"] = tag
                ob.pop("meta", None)
                variants.append(ob)
        if variants:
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
        if row["mode"] == "direct":
            sources = direct_profiles(regular, topology)
        else:
            sources = [(p, RELAY_PREFIX + p.get("remarks", "").removeprefix(RELAY_PREFIX), None)
                       for p in regular if p["meta"]["routeNode"] == row["node"]]
        for source, label, direct in sources:
            p = copy.deepcopy(source)
            if direct is not None:
                p["outbounds"] = [direct if o.get("tag") == "proxy" else o for o in p["outbounds"]]
            p["remarks"] = label
            p["meta"] = dict(p.get("meta", {}), serverDescription=label, routeMode=row["mode"],
                             routeRow=row["id"] + ":" + p["meta"]["sourceTag"])
            _require(not p.get("routing", {}).get("balancers"), "Manual profiles must remain individual")
            manual.append(p)
    extras = [p for p in profiles if not p.get("meta", {}).get("routeAuto") and p not in regular]
    return _clean_xray([grouped[0], *manual, *copy.deepcopy(extras)])


def rewrite_mihomo(config, direct, topology):
    result = copy.deepcopy(config)
    proxies = result.get("proxies", [])
    groups = result.get("proxy-groups", [])
    relay = {r["address"] for r in topology.get("moscow", [])}
    names = {g["name"] for g in groups}
    rename = {}
    for p in proxies:
        old = p["name"]
        _require(old not in rename, "Duplicate original proxy name")
        stem = existing_label(old, p.get("server"), relay)
        name = stem
        for i in range(2, len(proxies) + len(groups) + 2):
            if name not in names:
                break
            name = f"{stem} ({i})"
        _require(name not in names, "Duplicate cleaned proxy name")
        names.add(name)
        rename[old] = p["name"] = name

    direct_names = []
    for _, label, ob in direct:
        if label not in names:
            proxies.append(direct_mihomo(label, ob))
            names.add(label)
            direct_names.append(label)

    for p in proxies:
        if p.get("dialer-proxy") in rename:
            p["dialer-proxy"] = rename[p["dialer-proxy"]]
    for g in groups:
        if not isinstance(g.get("proxies"), list):
            continue
        members = g["proxies"]
        contains_fi = any(re.search(r"🇫🇮", n) for n in members)
        g["proxies"] = [rename.get(n, n) for n in members]
        if contains_fi and (g.get("type") in ("fallback", "smart", "url-test", "load-balance")
                            or re.match(r"^🇫🇮", g["name"])):
            # Insert before any reserve group rather than overriding its fallback policy.
            i = next((i for i,n in enumerate(g["proxies"]) if n in names and n not in rename.values()
                      and ("Резерв" in n or "Reserve" in n)), len(g["proxies"]))
            g["proxies"][i:i] = direct_names

    rules = result.get("rules")
    if isinstance(rules, list):
        for i, rule in enumerate(rules):
            parts = rule.split(",")
            j = -2 if parts[-1] in ("no-resolve","src") else -1
            if len(parts) >= abs(j) and parts[j] in rename:
                parts[j] = rename[parts[j]]
                rules[i] = ",".join(parts)
    return result
