package app.ghostly.core.mihomo

/** Resolve the entire plan before mutation. A missing row or a partial acknowledgement is not success. */
internal suspend fun confirmPicks(
    picks: List<MihomoPick>,
    members: suspend (String) -> List<String>,
    select: suspend (String, String) -> Boolean,
    selected: suspend (String) -> String?,
    close: suspend () -> Unit,
): Boolean {
    if (picks.isEmpty()) return true // native provider controls its own route (no explicit selector action)
    val providers = mutableMapOf<String, List<String>>()
    val targets = mutableMapOf<String, String>()
    for (p in picks) {
        if (!p.uniqueLabel) return false
        val choice = p.choice ?: run {
            val provider = p.provider ?: return false
            val names = providers[provider] ?: members(provider).also { providers[provider] = it }
            val name = p.expectedName ?: names.getOrNull(p.providerIndex) ?: return false
            if (names.count { it == name } != 1) return false
            name
        }
        if (targets.put(p.group, choice)?.let { it != choice } == true) return false
    }
    for ((group, name) in targets) if (!select(group, name)) return false
    if (targets.any { (group, name) -> selected(group) != name }) return false
    close()
    return true
}
