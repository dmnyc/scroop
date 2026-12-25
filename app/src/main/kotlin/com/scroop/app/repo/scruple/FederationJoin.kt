package com.scroop.app.repo.scruple

import money.scruple.ecash.GuardianInfo

/** Cleans up a typed guardian address. The wallet needs a full URL, so a bare host gets https. */
internal fun normalizeGuardianUrl(input: String): String {
    val clean = input.trim().trimEnd('/')
    return if (clean.isEmpty() || "://" in clean) clean else "https://$clean"
}

/** Every guardian's host, in order and without repeats. */
internal fun guardianHosts(urls: List<String>): List<String> =
    urls.mapNotNull { formatFederationHost(it)?.lowercase() }.distinct()

/**
 * What to tell the user after joining through [url]. Every guardian of a federation leads to the
 * same one, so joining through a second guardian changes nothing and needs explaining.
 */
internal fun joinResultMessage(url: String, guardians: List<GuardianInfo>, alreadyJoined: Boolean): String {
    if (!alreadyJoined) return "Joined a federation with ${guardians.size} guardians."
    val host = formatFederationHost(url)?.lowercase()
    val guardian = guardians.firstOrNull { formatFederationHost(it.url)?.lowercase() == host }
        ?: return "You're already in this federation."
    val name = guardian.name.ifBlank { host.orEmpty() }
    return "You're already in this federation. $name is one of its ${guardians.size} guardians."
}
