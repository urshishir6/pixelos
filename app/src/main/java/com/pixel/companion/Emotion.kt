package com.pixel.companion

/** All faces Pixel can make. NEUTRAL is the resting face between interactions. */
enum class Emotion(val tag: String) {
    NEUTRAL("neutral"), HAPPY("happy"), SAD("sad"), ANGRY("angry"), SLEEPY("sleepy"),
    EXCITED("excited"), SURPRISED("surprised"), CONFUSED("confused"), CURIOUS("curious"),
    THINKING("thinking"), LISTENING("listening"), SPEAKING("speaking"),
    EMBARRASSED("embarrassed"), PLAYFUL("playful"), ANNOYED("annoyed");

    companion object {
        fun fromTag(t: String?): Emotion? {
            val k = t?.trim()?.lowercase() ?: return null
            return values().firstOrNull { it.tag == k }
        }

        /** Tags the language model may choose for a reply. */
        val modelTags: String = values()
            .filter { it != LISTENING && it != SPEAKING && it != THINKING && it != SLEEPY }
            .joinToString(", ") { it.tag }
    }
}

/**
 * Emotion state machine. A face is chosen from (a) a base emotion driven by the
 * conversation state and (b) a temporary reaction with an expiry. Nothing here ever
 * picks an emotion at random: every change comes from a named cause.
 */
class EmotionManager {
    @Volatile private var base = Emotion.NEUTRAL
    @Volatile private var reaction: Emotion? = null
    @Volatile private var until = 0L

    fun setBase(e: Emotion) { base = e }
    fun react(e: Emotion, ms: Long) { reaction = e; until = System.currentTimeMillis() + ms }
    fun hold(e: Emotion) = react(e, 120_000)
    fun clearReaction() { reaction = null }
    fun current(): Emotion {
        val r = reaction
        return if (r != null && System.currentTimeMillis() < until) r else base
    }
}

/** What the face view needs to know each frame. Implemented by [PixelCore]. */
interface FaceState {
    val emotion: Emotion
    val talking: Boolean
    val asleep: Boolean
    val level: Float
}
