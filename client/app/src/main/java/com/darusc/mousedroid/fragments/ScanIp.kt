package com.darusc.mousedroid.fragments

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.databinding.DataBindingUtil
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.setFragmentResult
import androidx.navigation.fragment.findNavController
import com.darusc.mousedroid.R
import com.darusc.mousedroid.databinding.FragmentScanIpBinding
import com.darusc.mousedroid.networking.getWifiAddress
import com.darusc.mousedroid.scan.IpTextParser
import com.darusc.mousedroid.scan.IpVotes
import com.darusc.mousedroid.viewmodels.ConnectionViewModel
import com.google.android.gms.tasks.Tasks
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Reads the computer's IP address from its screen with the camera.
 * The chosen address is returned to the device list as a fragment result.
 * The recognition runs on the phone, works offline and doesn't save any pictures.
 */
class ScanIp : Fragment() {

    private val TAG = "Mousedroid"

    private lateinit var binding: FragmentScanIpBinding

    private val connectionViewModel: ConnectionViewModel by activityViewModels()

    private var analysisExecutor: ExecutorService? = null
    private var recognizer: TextRecognizer? = null
    private var imageAnalysis: ImageAnalysis? = null

    // Used only on the analysis thread
    private val votes = IpVotes()

    /** True while the found addresses are shown */
    @Volatile private var paused = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else showPermissionNeeded()
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_scan_ip, container, false)
        binding.lifecycleOwner = viewLifecycleOwner
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Don't jump to the previous computer while a new one is being chosen
        connectionViewModel.autoReconnectPaused = true

        analysisExecutor = Executors.newSingleThreadExecutor()
        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        binding.btnScanBack.setOnClickListener { findNavController().popBackStack() }
        binding.btnScanAgain.setOnClickListener { startScanning() }
        binding.btnAllowCamera.setOnClickListener { onAllowCameraClick() }

        if (hasCameraPermission()) {
            startCamera()
        } else {
            showPermissionNeeded()
            if (savedInstanceState == null) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The permission could have been granted in the system settings
        if (imageAnalysis == null && hasCameraPermission()) {
            startCamera()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The activity isn't recreated when the phone is rotated
        binding.scanPreview.display?.let { imageAnalysis?.targetRotation = it.rotation }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        connectionViewModel.autoReconnectPaused = false
        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null
        analysisExecutor?.shutdown()
        analysisExecutor = null
        recognizer?.close()
        recognizer = null
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

    private fun showPermissionNeeded() {
        binding.scanMessage.text = getString(R.string.scanPermission)
        binding.btnAllowCamera.isVisible = true
    }

    private fun onAllowCameraClick() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        } else {
            // Android doesn't show the question again after it was denied for good
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", requireContext().packageName, null)
            })
        }
    }

    private fun startCamera() {
        if (imageAnalysis != null) return
        val executor = analysisExecutor ?: return

        // Small text needs more than the default 640x480
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1920, 1080),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        imageAnalysis = analysis

        startScanning()

        val context = requireContext()
        val cameraProvider = ProcessCameraProvider.getInstance(context)
        cameraProvider.addListener({
            // The screen could have been closed in the meantime
            if (view == null || imageAnalysis !== analysis) return@addListener
            try {
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(binding.scanPreview.surfaceProvider)
                analysis.setAnalyzer(executor) { analyze(it) }
                cameraProvider.get().apply {
                    unbindAll()
                    bindToLifecycle(viewLifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Camera: ${e.message}")
                binding.scanMessage.text = getString(R.string.scanCameraFailed)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun startScanning() {
        binding.scanMessage.text = getString(R.string.scanHint)
        binding.scanResults.removeAllViews()
        binding.btnScanAgain.isVisible = false
        binding.btnAllowCamera.isVisible = false
        paused = false
    }

    /**
     * Runs on the analysis thread. Blocks it until the text is read,
     * the frames that come in the meantime are dropped.
     */
    private fun analyze(image: ImageProxy) {
        val addresses = image.use {
            if (paused) return
            try {
                readAddresses(it)
            } catch (e: Exception) {
                // e.g. the screen was closed while the text was being read
                Log.d(TAG, "Text recognition: ${e.message}")
                return
            }
        }

        val found = votes.addFrame(addresses)?.takeIf { false } ?: return
        votes.clear()
        paused = true
        activity?.runOnUiThread { showAddresses(found) }
    }

    private fun readAddresses(image: ImageProxy): List<String> {
        val recognizer = recognizer ?: return emptyList()
        val rotation = image.imageInfo.rotationDegrees
        val uprightWidth = if (rotation % 180 == 0) image.width else image.height

        val text = Tasks.await(recognizer.process(InputImage.fromBitmap(image.toBitmap(), rotation)))
        val lines = text.textBlocks.flatMap { it.lines }
        // Off unless enabled over adb: setprop log.tag.Mousedroid VERBOSE
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, "Scan ${image.width}x${image.height} rotated $rotation: " +
                    lines.joinToString { "\"${it.text}\" ${it.boundingBox?.toShortString()}" })
        }
        return lines
            // The end of a line that touches the edge can be cut off: 192.168.1.15 -> 192.168.1.1
            .filter { line -> (line.boundingBox?.right ?: 0) < uprightWidth * 0.98 }
            .flatMap { IpTextParser.findAddresses(it.text) }
    }

    private fun showAddresses(found: List<String>) {
        if (view == null) return

        val phone = getWifiAddress(requireContext())
        val addresses = IpTextParser
            .rank(found, phone?.address?.hostAddress, phone?.prefixLength ?: 24)
            .take(MAX_RESULTS)
        if (addresses.isEmpty()) {
            startScanning()
            return
        }

        binding.scanMessage.text = getString(R.string.scanFound)
        binding.scanResults.removeAllViews()
        addresses.forEach { address ->
            val button = layoutInflater.inflate(
                R.layout.scan_ip_result, binding.scanResults, false
            ) as MaterialButton
            button.text = address
            button.setOnClickListener { choose(address) }
            binding.scanResults.addView(button)
        }
        binding.btnScanAgain.isVisible = true
    }

    private fun choose(address: String) {
        setFragmentResult(RESULT_KEY, bundleOf(RESULT_ADDRESS to address))
        findNavController().popBackStack()
    }

    companion object {
        const val RESULT_KEY = "scanned_ip"
        const val RESULT_ADDRESS = "address"

        private const val MAX_RESULTS = 3
    }
}
