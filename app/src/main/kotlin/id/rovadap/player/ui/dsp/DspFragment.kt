package id.rovadap.player.ui.dsp

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.chip.Chip
import id.rovadap.core.model.CrossfeedLevel
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.EqBandConfig
import id.rovadap.core.model.EqFilterType
import id.rovadap.core.model.EqPreset
import id.rovadap.core.model.ReplayGainMode
import id.rovadap.player.R
import id.rovadap.player.databinding.DialogEditBandBinding
import id.rovadap.player.databinding.FragmentDspBinding
import id.rovadap.player.databinding.ItemEqBandBinding
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

class DspFragment : Fragment() {

    private var _binding: FragmentDspBinding? = null
    private val binding get() = _binding!!

    private val viewModel: DspViewModel by viewModels()
    private val bandRows = mutableListOf<ItemEqBandBinding>()
    private var suppressUiEvents = false
    private var lastPresetNames: List<String> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDspBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        buildEqBandRows()
        setupListeners()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.dspConfig.collect { renderConfig(it) }
                }
                launch {
                    viewModel.presets.collect { renderPresets(it, viewModel.dspConfig.value.presetName) }
                }
            }
        }
    }

    private fun buildEqBandRows() {
        bandRows.clear()
        binding.containerEqBands.removeAllViews()
        val inflater = LayoutInflater.from(requireContext())

        for (index in 0 until 10) {
            val rowBinding = ItemEqBandBinding.inflate(inflater, binding.containerEqBands, false)
            rowBinding.seekBandGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || suppressUiEvents) return
                    val gainDb = (progress - 24) * 0.5f
                    rowBinding.tvBandGain.text = formatDb(gainDb)
                    viewModel.setBandGain(index, gainDb)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })

            rowBinding.tvBandBadge.setOnClickListener {
                val band = viewModel.dspConfig.value.bands.getOrNull(index) ?: return@setOnClickListener
                showEditBandDialog(band)
            }

            bandRows += rowBinding
            binding.containerEqBands.addView(rowBinding.root)
        }
    }

    private fun setupListeners() {
        binding.switchBypass.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) viewModel.setBypass(checked)
        }
        binding.btnResetFlat.setOnClickListener { viewModel.resetFlat() }
        binding.btnSavePreset.setOnClickListener { showSavePresetDialog() }

        binding.seekPreamp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressUiEvents) return
                viewModel.setPreampDb((progress - 24) * 0.5f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.switchAutoPreamp.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) viewModel.setAutoPreamp(checked)
        }
        binding.switchLimiter.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) viewModel.setLimiterEnabled(checked)
        }

        binding.chipRgOff.setOnClickListener { viewModel.setReplayGainMode(ReplayGainMode.OFF) }
        binding.chipRgTrack.setOnClickListener { viewModel.setReplayGainMode(ReplayGainMode.TRACK) }
        binding.chipRgAlbum.setOnClickListener { viewModel.setReplayGainMode(ReplayGainMode.ALBUM) }

        binding.seekRgFallback.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressUiEvents) return
                viewModel.setReplayGainFallbackDb((progress - 24) * 0.5f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekBalance.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressUiEvents) return
                viewModel.setStereoBalance((progress - 20) * 0.05f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.chipCfOff.setOnClickListener { viewModel.setCrossfeedLevel(CrossfeedLevel.OFF) }
        binding.chipCfLow.setOnClickListener { viewModel.setCrossfeedLevel(CrossfeedLevel.LOW) }
        binding.chipCfMed.setOnClickListener { viewModel.setCrossfeedLevel(CrossfeedLevel.MEDIUM) }
        binding.chipCfHigh.setOnClickListener { viewModel.setCrossfeedLevel(CrossfeedLevel.HIGH) }
    }

    private fun renderConfig(cfg: DspConfig) {
        suppressUiEvents = true
        try {
            binding.switchBypass.isChecked = cfg.bypass

            val preampProgress = ((cfg.preampDb * 2.0f).roundToInt() + 24).coerceIn(0, 48)
            binding.seekPreamp.progress = preampProgress
            val effPreamp = cfg.effectivePreampDb()
            binding.tvPreampValue.text = if (cfg.autoPreamp && effPreamp != cfg.preampDb) {
                "${formatDb(cfg.preampDb)} (Eff ${formatDb(effPreamp)})"
            } else {
                formatDb(cfg.preampDb)
            }

            binding.switchAutoPreamp.isChecked = cfg.autoPreamp
            binding.switchLimiter.isChecked = cfg.limiterEnabled

            when (cfg.replayGainMode) {
                ReplayGainMode.OFF -> binding.chipRgOff.isChecked = true
                ReplayGainMode.TRACK -> binding.chipRgTrack.isChecked = true
                ReplayGainMode.ALBUM -> binding.chipRgAlbum.isChecked = true
            }

            val rgFallbackProgress = ((cfg.replayGainFallbackDb * 2.0f).roundToInt() + 24).coerceIn(0, 36)
            binding.seekRgFallback.progress = rgFallbackProgress
            binding.seekRgFallback.isEnabled = cfg.replayGainMode != ReplayGainMode.OFF && !cfg.bypass
            binding.tvRgFallbackValue.text = formatDb(cfg.replayGainFallbackDb)

            val balProgress = ((cfg.stereoBalance * 20.0f).roundToInt() + 20).coerceIn(0, 40)
            binding.seekBalance.progress = balProgress
            binding.tvBalanceValue.text = when {
                cfg.stereoBalance < -0.02f -> "L ${(kotlin.math.abs(cfg.stereoBalance) * 100).roundToInt()}%"
                cfg.stereoBalance > 0.02f -> "R ${(cfg.stereoBalance * 100).roundToInt()}%"
                else -> "Center"
            }

            when (cfg.crossfeedLevel) {
                CrossfeedLevel.OFF -> binding.chipCfOff.isChecked = true
                CrossfeedLevel.LOW -> binding.chipCfLow.isChecked = true
                CrossfeedLevel.MEDIUM -> binding.chipCfMed.isChecked = true
                CrossfeedLevel.HIGH -> binding.chipCfHigh.isChecked = true
            }

            cfg.bands.forEachIndexed { idx, band ->
                val row = bandRows.getOrNull(idx) ?: return@forEachIndexed
                row.tvBandBadge.text = formatBandBadge(band)
                row.tvBandBadge.alpha = if (band.enabled && !cfg.bypass) 1.0f else 0.45f
                row.seekBandGain.isEnabled = band.enabled && !cfg.bypass
                val isPassFilter = band.filterType == EqFilterType.LOW_PASS ||
                    band.filterType == EqFilterType.HIGH_PASS
                row.seekBandGain.visibility = if (isPassFilter) View.GONE else View.VISIBLE
                row.tvBandGain.text = if (isPassFilter) "FILTER" else formatDb(band.gainDb)
                row.seekBandGain.progress = ((band.gainDb * 2.0f).roundToInt() + 24).coerceIn(0, 48)
            }

            for (i in 0 until binding.chipGroupPresets.childCount) {
                val chip = binding.chipGroupPresets.getChildAt(i) as? Chip ?: continue
                chip.isChecked = chip.text.toString() == cfg.presetName
            }
        } finally {
            suppressUiEvents = false
        }
    }

    private fun renderPresets(presets: List<EqPreset>, activeName: String) {
        val names = presets.map { it.name }
        if (names == lastPresetNames) return
        lastPresetNames = names

        binding.chipGroupPresets.removeAllViews()
        presets.forEach { preset ->
            val chip = Chip(requireContext()).apply {
                text = preset.name
                isCheckable = true
                isChecked = preset.name == activeName
                setOnClickListener { viewModel.applyPreset(preset) }
                if (!preset.isBuiltIn) {
                    setOnLongClickListener {
                        AlertDialog.Builder(requireContext())
                            .setTitle("Delete Preset")
                            .setMessage("Remove custom preset \"${preset.name}\"?")
                            .setPositiveButton("Delete") { _, _ -> viewModel.deletePreset(preset.name) }
                            .setNegativeButton("Cancel", null)
                            .show()
                        true
                    }
                }
            }
            binding.chipGroupPresets.addView(chip)
        }
    }

    private fun showSavePresetDialog() {
        val input = EditText(requireContext()).apply {
            hint = "Preset name (e.g. Redmi IEM)"
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.dsp_save_preset)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                viewModel.savePreset(input.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showEditBandDialog(band: EqBandConfig) {
        val dialogBinding = DialogEditBandBinding.inflate(layoutInflater)
        dialogBinding.switchBandEnabled.isChecked = band.enabled
        dialogBinding.etFrequencyHz.setText(band.frequencyHz.roundToInt().toString())
        dialogBinding.etQFactor.setText(String.format(Locale.US, "%.2f", band.q))

        val types = EqFilterType.entries
        val adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            types.map { it.label }
        )
        dialogBinding.spinnerFilterType.adapter = adapter
        dialogBinding.spinnerFilterType.setSelection(types.indexOf(band.filterType).coerceAtLeast(0))

        AlertDialog.Builder(requireContext())
            .setTitle("Band ${band.index + 1} Parametric Settings")
            .setView(dialogBinding.root)
            .setPositiveButton("Apply") { _, _ ->
                val freq = dialogBinding.etFrequencyHz.text.toString().toDoubleOrNull() ?: band.frequencyHz
                val q = dialogBinding.etQFactor.text.toString().toFloatOrNull() ?: band.q
                val type = types.getOrElse(dialogBinding.spinnerFilterType.selectedItemPosition) { band.filterType }
                val enabled = dialogBinding.switchBandEnabled.isChecked
                viewModel.updateBandParams(band.index, freq, q, type, enabled)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun formatBandBadge(band: EqBandConfig): String {
        val freqStr = if (band.frequencyHz >= 1000.0) {
            val k = band.frequencyHz / 1000.0
            if (k % 1.0 == 0.0) "${k.toInt()}k" else String.format(Locale.US, "%.1fk", k)
        } else {
            "${band.frequencyHz.roundToInt()}"
        }
        val typeShort = when (band.filterType) {
            EqFilterType.PEAKING -> "PK"
            EqFilterType.LOW_SHELF -> "LS"
            EqFilterType.HIGH_SHELF -> "HS"
            EqFilterType.LOW_PASS -> "LP"
            EqFilterType.HIGH_PASS -> "HP"
        }
        return String.format(Locale.US, "%s Hz • %s • Q%.1f", freqStr, typeShort, band.q)
    }

    private fun formatDb(db: Float): String {
        return if (db > 0.05f) {
            String.format(Locale.US, "+%.1f dB", db)
        } else {
            String.format(Locale.US, "%.1f dB", db)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        bandRows.clear()
        _binding = null
    }
}
