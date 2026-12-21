package id.rovadap.player.ui.player

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import id.rovadap.core.audio.controller.SleepTimerController
import id.rovadap.player.ui.TimeFormatter

object SleepTimerDialogHelper {

    fun show(context: Context) {
        val current = SleepTimerController.state.value
        val options = mutableListOf(
            "15 minutes",
            "30 minutes",
            "45 minutes",
            "60 minutes",
            "90 minutes",
            "Custom (minutes)…"
        )
        if (current.isActive) {
            options += "Turn Off Timer (${TimeFormatter.formatMs(current.remainingMs)} left)"
        }

        val minutesValues = intArrayOf(15, 30, 45, 60, 90)
        AlertDialog.Builder(context)
            .setTitle("Sleep Timer")
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    which < minutesValues.size -> {
                        val mins = minutesValues[which]
                        SleepTimerController.startMinutes(mins)
                        Toast.makeText(context, "Sleep timer set for $mins min", Toast.LENGTH_SHORT).show()
                    }
                    which == minutesValues.size -> showCustomMinutesDialog(context)
                    else -> {
                        SleepTimerController.cancel()
                        Toast.makeText(context, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showCustomMinutesDialog(context: Context) {
        val input = EditText(context).apply {
            hint = "Minutes (1 - 720)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(context)
            .setTitle("Custom Sleep Timer")
            .setView(input)
            .setPositiveButton("Start") { _, _ ->
                val mins = input.text.toString().toIntOrNull()?.coerceIn(1, 720)
                if (mins != null) {
                    SleepTimerController.startMinutes(mins)
                    Toast.makeText(context, "Sleep timer set for $mins min", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
