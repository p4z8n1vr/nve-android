package com.p4z8n1vr.nve

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.content.res.Configuration
import com.p4z8n1vr.nve.databinding.ActivityMainBinding
import com.p4z8n1vr.nve.databinding.ItemArchiveBinding
import java.util.Locale
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val workspace = Workspace(File("/storage/emulated/0/NVE-Android"))
    private val worker = Executors.newSingleThreadExecutor()
    private var busy = false
    private var selected: File? = null
    private var mapping: Mapping? = null

    private lateinit var binding: ActivityMainBinding

    // Keep patch.log readable across device locales.
    private val reportStrings by lazy {
        createConfigurationContext(Configuration().apply { setLocale(Locale.ENGLISH) }).resources
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        binding.grantAccess.setText(if (access) R.string.access_granted else R.string.grant_access)
        binding.refreshFiles.isEnabled = !busy && access
        binding.registerDlcs.isEnabled = !busy
        binding.allowRaw.isEnabled = !busy
        val plan = mapping
        binding.patchFiles.isEnabled = !busy && access && selected != null && plan != null && runCatching {
            workspace.inputs(plan).values.all { it.isFile && it.canRead() } &&
                workspace.output.listFiles()?.isEmpty() == true
        }.getOrDefault(false)
    }

    private fun scan() {
        if (busy) return
        binding.archiveRows.removeAllViews()
        binding.dlcSummary.visibility = View.GONE
        binding.registerDlcs.visibility = View.GONE
        binding.outputWarning.visibility = View.GONE
        selected = null
        mapping = null
        binding.oivLabel.setText(R.string.oiv_unavailable)
        try {
            if (!Environment.isExternalStorageManager()) {
                binding.archiveStatus.setText(R.string.access_required)
                return
            }
            workspace.initialize()
            val files = workspace.installers()
            if (files.size != 1) {
                binding.oivLabel.setText(if (files.isEmpty()) R.string.oiv_missing else R.string.oiv_multiple)
                binding.archiveStatus.setText(R.string.oiv_prompt)
                return
            }
            val file = files.single()
            val plan = workspace.mapping(file)
            binding.oivLabel.text = plan.edition?.let {
                getString(R.string.oiv_edition, getString(it), file.name)
            } ?: getString(R.string.oiv_file, file.name)
            showArchives(plan)
            selected = file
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
        val packs = plan.externalDlc.size
        if (packs > 0) {
            binding.dlcSummary.text = resources.getQuantityString(R.plurals.external_dlcs, packs, packs)
            binding.dlcSummary.visibility = View.VISIBLE
        }
        if (plan.hasRegistrations) binding.registerDlcs.visibility = View.VISIBLE
        if (workspace.output.listFiles()?.isNotEmpty() == true) binding.outputWarning.visibility = View.VISIBLE
    }

    private fun startPatch() {
        val file = selected ?: return
        val plan = mapping ?: return
        val registerDlc = plan.hasRegistrations && binding.registerDlcs.isChecked
        val allowRaw = binding.allowRaw.isChecked
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_title)
            .setMessage(if (plan.externalDlc.isEmpty()) R.string.confirm_archives_only else R.string.confirm_message)
            .setNegativeButton(R.string.cancel_patch, null)
            .setPositiveButton(R.string.confirm_patch) { _, _ ->
                busy = true
                controls()
                binding.patchLog.text = ""
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                worker.execute { patch(file, plan, registerDlc, allowRaw) }
            }
            .show()
    }

    private fun patch(file: File, plan: Mapping, registerDlc: Boolean, allowRaw: Boolean) {
        try {
            val fresh = workspace.mapping(file)
            check(fresh.matches(plan)) { getString(R.string.oiv_changed) }
            val output = Patcher.patch(file, fresh, workspace, registerDlc, allowRaw, reportStrings) {
                log(it.render(resources))
            }
            log(getString(R.string.patch_success, output.path))
        } catch (e: Exception) {
            log(getString(R.string.patch_error, e.describe(resources)))
        } finally {
            runOnUiThread {
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                scan()
            }
        }
    }

    private fun log(message: String) {
        runOnUiThread {
            val previous = binding.patchLog.text.toString().takeLast(18_000)
            binding.patchLog.text = "$previous$message\n"
        }
    }
}
