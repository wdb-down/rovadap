package id.rovadap.player.ui.dap

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.DialogFragment
import id.rovadap.player.R
import id.rovadap.player.databinding.DialogDapDspBinding
import id.rovadap.player.ui.dsp.DspFragment

/**
 * Full-screen DSP/EQ overlay inside Dedicated DAP Mode.
 * Keeps every DSP feature (10-band EQ, presets, preamp, ReplayGain, balance,
 * crossfeed, limiter) available without leaving the DAP task.
 */
class DapDspDialogFragment : DialogFragment() {

    private var _binding: DialogDapDspBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogDapDspBinding.inflate(inflater, container, false)
        binding.btnCloseDsp.setOnClickListener { dismiss() }
        if (childFragmentManager.findFragmentById(R.id.dspFragmentContainer) == null) {
            childFragmentManager.beginTransaction()
                .replace(R.id.dspFragmentContainer, DspFragment())
                .commit()
        }
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawableResource(android.R.color.black)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
