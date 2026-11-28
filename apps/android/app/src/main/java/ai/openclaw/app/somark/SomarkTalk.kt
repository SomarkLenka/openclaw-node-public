package ai.openclaw.app.somark

import ai.openclaw.app.GatewayAgentSummary

/** Agent id from an agent-scoped session key ("agent:solen:node-…" → "solen"), or null. */
internal fun somarkAgentIdFromSessionKey(sessionKey: String?): String? {
  val parts = sessionKey?.trim()?.split(':') ?: return null
  if (parts.size < 3 || parts[0] != "agent") return null
  return parts[1].trim().takeIf { it.isNotEmpty() }
}

/** How an agent is named on the call notification: its display name, else its id, capitalised. */
internal fun somarkAgentLabel(
  agentId: String?,
  agents: List<GatewayAgentSummary>,
): String? {
  val id = agentId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  val name = agents.firstOrNull { it.id == id }?.name?.trim()?.takeIf { it.isNotEmpty() }
  return name ?: id.replaceFirstChar { it.uppercaseChar() }
}

/** The agents offered as Talk buttons on the connection notification: at most [limit], in gateway order. */
internal fun somarkTalkShortcutAgents(
  agents: List<GatewayAgentSummary>,
  limit: Int = 2,
): List<GatewayAgentSummary> = agents.filter { it.id.isNotBlank() }.distinctBy { it.id }.take(limit)
