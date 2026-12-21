package id.rovadap.player.ui

internal object TimeFormatter {
    fun formatMs(ms: Long): String {
        if (ms <= 0L) return "00:00"
        val totalSeconds = ms / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L

        val sb = StringBuilder(8)
        if (hours > 0L) {
            sb.append(hours).append(':')
        }
        if (minutes < 10L) sb.append('0')
        sb.append(minutes).append(':')
        if (seconds < 10L) sb.append('0')
        sb.append(seconds)
        return sb.toString()
    }
}
