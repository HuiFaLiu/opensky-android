package app.opensky.core

/**
 * Port of opensky/app/conversation.js:
 * Keeps rolling multi-turn conversation history and detects pure conversational follow-ups / corrections
 * so the assistant remembers context and resolves user corrections without re-clicking the screen.
 */
class ConversationMemory(private val maxTurns: Int = 12) {
    private val turns = ArrayDeque<ConversationTurn>()

    private val followUpPatterns = listOf(
        Regex("""^(?:what|which (?:one|option|name)) did (?:i|you|we) (?:just |originally )?(?:say|ask|mean|mention|choose|pick|recommend|call|decide|discuss)\b""", RegexOption.IGNORE_CASE),
        Regex("""^what (?:was|were) (?:my|your|our) (?:last|previous|original|first) (?:answer|question|message|choice)\b""", RegexOption.IGNORE_CASE),
        Regex("""^(?:what were we (?:talking about|discussing)|do you remember what (?:i|we) (?:said|asked|discussed))\b""", RegexOption.IGNORE_CASE),
        Regex("""^(?:can you )?(?:repeat|rephrase|explain|summarize) (?:that answer|your (?:last |previous )?(?:answer|reply)|our conversation)\b""", RegexOption.IGNORE_CASE),
        Regex("""^(?:(?:no|actually|sorry)[, ]+)?(?:i (?:meant|was (?:asking|talking) about|had that backwards)|that(?:'s| is) not what i (?:meant|asked)|you misunderstood)\b""", RegexOption.IGNORE_CASE),
        Regex("""^(?:我刚才|你刚才|刚才|上一句|上一个回答|你上一次|重复一下|再解释一下|我不是这个意思|我说的是|你理解错了|你记得我刚才)""")
    )

    private val visualHints = Regex(
        """(\b(?:screen|screenshot|display|visible|window|tab|page|link|button|dialog|menu|field|panel|icon|error|image)\b|屏幕|界面|页面|按钮|图标|弹窗|菜单|输入框|上面|下面)""",
        RegexOption.IGNORE_CASE
    )

    private val actionHints = Regex(
        """(\b(?:click|tap|press|select|open|close|launch|switch|scroll|type|search|show|point|send|save|delete|run|play|go to|navigate)\b|打开|点击|点一下|滑动|滚动|输入|搜索|搜一下|发送|发给|关闭|返回|删除|买|下单)""",
        RegexOption.IGNORE_CASE
    )

    @Synchronized
    fun recordUser(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        append(ConversationTurn("user", clean))
    }

    @Synchronized
    fun recordAssistant(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        append(ConversationTurn("assistant", clean))
    }

    private fun append(turn: ConversationTurn) {
        turns.addLast(turn)
        while (turns.size > maxTurns) {
            turns.removeFirst()
        }
    }

    @Synchronized
    fun history(): List<ConversationTurn> = turns.toList()

    @Synchronized
    fun clear() = turns.clear()

    /**
     * Returns true when [text] is a pure conversational follow-up / correction referencing prior turns,
     * with no visual or UI-action intent (matching opensky/app/conversation.js).
     */
    @Synchronized
    fun isPureConversationFollowUp(text: String): Boolean {
        if (turns.isEmpty()) return false
        val q = text.trim().replace("’", "'").replace(Regex("""\s+"""), " ")
        if (q.isEmpty()) return false
        if (visualHints.containsMatchIn(q) || actionHints.containsMatchIn(q)) return false
        return followUpPatterns.any { it.containsMatchIn(q) }
    }
}
