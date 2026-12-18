package com.p4z8n1vr.nve

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.p4z8n1vr.nve.databinding.ActivityMainBinding
import com.p4z8n1vr.nve.databinding.ItemArchiveBinding
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private val workspace = Workspace(File("/storage/emulated/0/NVE-Android"))
    private val worker = Executors.newSingleThreadExecutor()
    private var busy = false
    private var mapping: Mapping? = null

    private lateinit var binding: ActivityMainBinding

    // Keep patch.log readable across device locales.
    private val reportStrings by lazy {
        createConfigurationContext(Configuration().apply { setLocale(Locale.ENGLISH) }).resources
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        binding.workspacePath.text = workspace.root.path
        binding.grantAccess.setOnClickListener { requestAccess() }
        binding.refreshFiles.setOnClickListener { scan() }
        binding.patchFiles.setOnClickListener { startPatch() }
        binding.archiveToggle.setOnClickListener {
            expandArchives(binding.archiveRows.visibility != View.VISIBLE)
        }
        binding.copyLog.setOnClickListener {
            val clip = ClipData.newPlainText(getString(R.string.log_title), binding.patchLog.text)
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            if (Build.VERSION.SDK_INT < 33) {
                Snackbar.make(binding.root, R.string.copied_log, Snackbar.LENGTH_SHORT)
                    .setAnchorView(binding.patchFiles).show()
            }
        }
    }

    private fun expandArchives(expand: Boolean) {
        binding.archiveRows.visibility = if (expand) View.VISIBLE else View.GONE
        binding.archiveToggle.rotation = if (expand) 180f else 0f
        binding.archiveToggle.contentDescription = getString(
            if (expand) R.string.hide_archives else R.string.show_archives
        )
    }

    override fun onResume() {
        super.onResume()
        if (!busy) scan()
    }

    private fun requestAccess() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun controls() {
        val access = Environment.isExternalStorageManager()
        binding.grantAccess.isEnabled = !busy && !access
        binding.grantAccess.visibility = if (access) View.GONE else View.VISIBLE
        binding.patchProgress.visibility = if (busy) View.VISIBLE else View.GONE
        binding.patchFiles.setText(if (busy) R.string.patch_busy else R.string.patch_files)
        binding.refreshFiles.isEnabled = !busy && access
        binding.registerDlcs.isEnabled = !busy
        binding.allowRaw.isEnabled = !busy
        val plan = mapping
        binding.patchFiles.isEnabled = !busy && access && plan != null && runCatching {
            workspace.inputs(plan).values.all { it.isFile && it.canRead() } &&
                workspace.output.listFiles()?.isEmpty() == true
        }.getOrDefault(false)
    }

    private fun scan() {
        if (busy) return
        binding.archiveRows.removeAllViews()
        expandArchives(false)
        binding.archiveToggle.visibility = View.GONE
        binding.archiveProgress.visibility = View.GONE
        binding.registerHint.visibility = View.GONE
        binding.installerName.setText(R.string.installer_generic)
        binding.dlcSummary.visibility = View.GONE
        binding.registerDlcs.visibility = View.GONE
        binding.outputWarning.visibility = View.GONE
        mapping = null
        binding.oivLabel.setText(R.string.oiv_unavailable)
        try {
            if (!Environment.isExternalStorageManager()) {
                binding.archiveStatus.setText(R.string.access_required)
                return
            }
            workspace.initialize()
            val files = workspace.installers()
            if (files.isEmpty() || files.size > 3) {
                binding.oivLabel.setText(if (files.isEmpty()) R.string.oiv_missing else R.string.oiv_multiple)
                binding.archiveStatus.setText(R.string.oiv_prompt)
                return
            }
            val plan = workspace.mapping(files)
            binding.installerName.setText(plan.edition ?: R.string.installer_generic)
            binding.oivLabel.text = if (plan.multipart) getString(R.string.full_ready)
                else getString(R.string.oiv_file, files.single().name)
            showArchives(plan)
            mapping = plan
        } catch (e: Exception) {
            binding.archiveStatus.text = getString(R.string.scan_error, e.describe(resources))
        } finally {
            controls()
        }
    }

    private fun showArchives(plan: Mapping) {
        val inputs = workspace.inputs(plan)
        var count = 0
        for ((path, file) in inputs) {
            val ready = file.isFile && file.canRead()
            if (ready) count++
            val row = ItemArchiveBinding.inflate(layoutInflater, binding.archiveRows, false).root
            row.text = path
            row.contentDescription = getString(
                if (ready) R.string.archive_ready else R.string.archive_missing, path
            )
            row.setTextColor(getColor(if (ready) R.color.archive_ready else R.color.archive_warning))
            val icon = if (ready) R.drawable.ic_archive_ready else R.drawable.ic_archive_missing
            row.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            binding.archiveRows.addView(row)
        }
        binding.archiveStatus.text = getString(R.string.archive_count, count, inputs.size)
        binding.archiveToggle.visibility = View.VISIBLE
        binding.archiveProgress.apply {
            max = inputs.size
            progress = count
            visibility = View.VISIBLE
        }
        expandArchives(count < inputs.size && !busy)
        val packs = plan.externalDlc.size
        if (packs > 0) {
            binding.dlcSummary.text = resources.getQuantityString(R.plurals.external_dlcs, packs, packs)
            binding.dlcSummary.visibility = View.VISIBLE
        }
        if (plan.hasRegistrations) {
            binding.registerDlcs.visibility = View.VISIBLE
            binding.registerHint.visibility = View.VISIBLE
        }
        if (workspace.output.listFiles()?.isNotEmpty() == true) binding.outputWarning.visibility = View.VISIBLE
    }

    private fun startPatch() {
        val plan = mapping ?: return
        val registerDlc = plan.hasRegistrations && binding.registerDlcs.isChecked
        val allowRaw = binding.allowRaw.isChecked
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_title)
            .setMessage(when {
                plan.multipart -> R.string.confirm_full
                plan.externalDlc.isEmpty() -> R.string.confirm_archives_only
                else -> R.string.confirm_message
            })
            .setNegativeButton(R.string.cancel_patch, null)
            .setPositiveButton(R.string.confirm_patch) { _, _ ->
                busy = true
                controls()
                expandArchives(false)
                binding.patchLog.text = ""
                binding.copyLog.visibility = View.GONE
                binding.logTitle.setText(R.string.patch_busy)
                scrollToLog()
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                worker.execute { patch(plan, registerDlc, allowRaw) }
            }
            .show()
    }

    private fun patch(plan: Mapping, registerDlc: Boolean, allowRaw: Boolean) {
        var result = R.string.patch_failed
        try {
            val fresh = workspace.mapping(workspace.installers())
            check(fresh.matches(plan)) { getString(R.string.oiv_changed) }
            val output = Patcher.patch(fresh, workspace, registerDlc, allowRaw, reportStrings) {
                log(it.render(resources))
            }
            log(getString(R.string.patch_success, output.path))
            result = R.string.patch_done
        } catch (e: Exception) {
            log(getString(R.string.patch_error, e.describe(resources)))
        } finally {
            runOnUiThread {
                busy = false
                binding.logTitle.setText(result)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                scan()
            }
        }
    }

    private val followLog = Runnable {
        val scroll = binding.mainScroll
        scroll.scrollTo(0, scroll.getChildAt(0).height)
    }

    private fun scrollToLog() {
        binding.mainScroll.removeCallbacks(followLog)
        binding.mainScroll.post(followLog)
    }

    private fun log(message: String) {
        runOnUiThread {
            val follow = !binding.mainScroll.canScrollVertically(1)
            binding.copyLog.visibility = View.VISIBLE
            val previous = binding.patchLog.text.toString().takeLast(18_000)
            binding.patchLog.text = "$previous$message\n"
            if (follow) scrollToLog()
        }
    }
}
