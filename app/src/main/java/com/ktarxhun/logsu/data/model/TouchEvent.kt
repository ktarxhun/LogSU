package com.ktarxhun.logsu.data.model

data class TouchEvent(
    val timestampMs: Long,
    val x: Float,
    val y: Float,
    val action: Int, // 0: DOWN, 1: UP, 2: MOVE
    val slot: Int = 0 // Coklu dokunma parmak yuvasi; eski kayitlarda 0
) {
    fun toLogLine(): String {
        return "$timestampMs,$x,$y,$action,$slot"
    }

    companion object {
        fun fromLogLine(line: String): TouchEvent? {
            val parts = line.split(",")
            if (parts.size >= 4) {
                return try {
                    TouchEvent(
                        timestampMs = parts[0].toLong(),
                        x = parts[1].toFloat(),
                        y = parts[2].toFloat(),
                        action = parts[3].toInt(),
                        slot = parts.getOrNull(4)?.toIntOrNull() ?: 0
                    )
                } catch (e: Exception) {
                    null
                }
            }
            return null
        }
    }
}
