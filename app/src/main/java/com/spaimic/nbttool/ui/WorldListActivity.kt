package com.spaimic.nbttool.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Toast
import android.graphics.Typeface
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.spaimic.nbttool.worlds.LocalWorldStore
import java.io.File

/**
 * Shows worlds imported into this app's own sandbox (not Minecraft's — see
 * LocalWorldStore for why). Tap a world to edit it; long-press for
 * "Open in Minecraft" (exports back to .mcworld and hands it to Minecraft) or
 * Delete. The + button imports a world either straight from Minecraft (via
 * Shizuku, read-only) or from a picked .mcworld/.mctemplate file.
 */
class WorldListActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private var worldDirs: List<File> = emptyList()
    private var myWorldsTapCount = 0
    private var lastMyWorldsTapMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (IntroActivityState.shouldPlayIntro(this)) {
            startActivity(Intent(this, IntroActivity::class.java))
        }
        title = "My Worlds"
        val myWorldsHeader = android.widget.TextView(this).apply {
            text = "My Worlds"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(8, 0, 8, 0)
            setOnClickListener { handleMyWorldsSecretTap() }
        }
        supportActionBar?.apply {
            setDisplayShowTitleEnabled(false)
            setDisplayShowCustomEnabled(true)
            customView = myWorldsHeader
        }

        val root = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        listView = ListView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val importButton = android.widget.Button(this).apply {
            text = "Import a world"
            setOnClickListener { showImportMenu() }
        }
        root.addView(listView)
        root.addView(importButton)
        val flatGeneratorButton = android.widget.Button(this).apply {
            text = "Custom Flat World Generator"
            setOnClickListener {
                startActivity(Intent(this@WorldListActivity, FlatWorldGeneratorActivity::class.java))
            }
        }
        root.addView(flatGeneratorButton)
        setContentView(root)

        listView.setOnItemClickListener { _, _, position, _ -> openWorld(worldDirs[position]) }
        listView.setOnItemLongClickListener { _, _, position, _ -> showWorldMenu(worldDirs[position]); true }
    }

    override fun onResume() {
        super.onResume()
        refreshWorldList()
    }

    private fun handleMyWorldsSecretTap() {
        if (ExperimentMode.isEnabled(this)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastMyWorldsTapMs > 900L) myWorldsTapCount = 0
        lastMyWorldsTapMs = now
        myWorldsTapCount++
        if (myWorldsTapCount >= 5) {
            myWorldsTapCount = 0
            showExperimentModeDialog()
        }
    }

    private fun showExperimentModeDialog() {
        if (ExperimentMode.isEnabled(this)) return
        android.app.AlertDialog.Builder(this)
            .setTitle("Activate Experiment Mode?")
            .setMessage("Experiment Mode let's you use these things: Deleting Chunks, Copying and Pasting Chunks. These features can be dangerous and should be used with caution. Use these features at your own risk as they can corrupt your world. Always make backups of worlds before proceed.")
            .setNegativeButton("NO", null)
            .setPositiveButton("YES") { _, _ ->
                ExperimentMode.enable(this)
                Toast.makeText(this, "Experiment Mode activated.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun refreshWorldList() {
        val infoPairs = LocalWorldStore.listLocalWorlds(this)
            .map { dir -> dir to LocalWorldStore.worldInfo(dir) }
            .sortedByDescending { it.second.lastPlayedEpoch }
        worldDirs = infoPairs.map { it.first }
        val rows = infoPairs.map { (dir, info) -> WorldRow(info.name, info.realName, info.dateLine, info.timeLine, LocalWorldStore.worldIconFile(dir)?.absolutePath) }
        listView.adapter = WorldRowAdapter(this, rows)
    }

    private fun openWorld(worldDir: File) {
        val intent = Intent(this, MapViewerActivity::class.java)
        intent.putExtra(MapViewerActivity.EXTRA_WORLD_PATH, worldDir.absolutePath)
        startActivity(intent)
    }

    private fun showWorldMenu(worldDir: File) {
        android.app.AlertDialog.Builder(this)
            .setTitle(LocalWorldStore.levelName(worldDir))
            .setItems(arrayOf("Rename", "Open in Minecraft", "Backup World", "Manage Backups", "Delete")) { _, which ->
                when (which) {
                    0 -> promptRenameWorld(worldDir)
                    1 -> openInMinecraft(worldDir)
                    2 -> createBackup(worldDir)
                    3 -> manageBackups(worldDir)
                    4 -> confirmDelete(worldDir)
                }
            }
            .show()
    }

    private fun promptRenameWorld(worldDir: File) {
        val input = android.widget.EditText(this).apply {
            setText(LocalWorldStore.levelName(worldDir))
            selectAll()
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Rename local world")
            .setMessage("This changes only the name shown in NBTForge. The level.dat world name will not be changed.")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                try {
                    val name = input.text.toString().trim()
                    if (name.isBlank()) throw IllegalArgumentException("World name cannot be empty")
                    LocalWorldStore.writeDisplayName(worldDir, name)
                    refreshWorldList()
                } catch (e: Exception) {
                    showErrorDialog(this, "Couldn't rename world", e)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createBackup(worldDir: File) {
        Thread {
            try {
                val backup = LocalWorldStore.createBackup(this, worldDir)
                runOnUiThread {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Backup created")
                        .setMessage("Backup saved successfully:\n${backup.name}")
                        .setPositiveButton("OK", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread { showErrorDialog(this, "Couldn't create backup", e) }
            }
        }.start()
    }

    private fun manageBackups(worldDir: File) {
        val backups = LocalWorldStore.listBackups(this, worldDir)
        if (backups.isEmpty()) {
            android.app.AlertDialog.Builder(this)
                .setTitle("World Backups")
                .setMessage("No backups exist for this world yet.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = backups.map { it.name }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("World Backups")
            .setItems(labels) { _, which -> showBackupMenu(worldDir, backups[which]) }
            .show()
    }

    private fun showBackupMenu(worldDir: File, backup: File) {
        android.app.AlertDialog.Builder(this)
            .setTitle(backup.name)
            .setItems(arrayOf("Restore", "Delete")) { _, which ->
                when (which) {
                    0 -> confirmRestore(worldDir, backup)
                    1 -> confirmDeleteBackup(backup, worldDir)
                }
            }
            .show()
    }

    private fun confirmRestore(worldDir: File, backup: File) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Restore backup?")
            .setMessage("This will replace the current local copy of this world with the selected backup. This cannot be undone unless you have another backup.")
            .setPositiveButton("Restore") { _, _ ->
                Thread {
                    try {
                        LocalWorldStore.restoreBackup(worldDir, backup)
                        runOnUiThread {
                            refreshWorldList()
                            android.app.AlertDialog.Builder(this)
                                .setTitle("Backup restored")
                                .setMessage("The world was restored successfully.")
                                .setPositiveButton("OK", null)
                                .show()
                        }
                    } catch (e: Exception) {
                        runOnUiThread { showErrorDialog(this, "Couldn't restore backup", e) }
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteBackup(backup: File, worldDir: File) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete backup?")
            .setMessage("This permanently deletes ${backup.name}.")
            .setPositiveButton("Delete") { _, _ ->
                try {
                    LocalWorldStore.deleteBackup(backup)
                    manageBackups(worldDir)
                } catch (e: Exception) {
                    showErrorDialog(this, "Couldn't delete backup", e)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(worldDir: File) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete this local copy?")
            .setMessage("This only deletes the copy inside this app — it does not touch anything in Minecraft.")
            .setPositiveButton("Delete") { _, _ ->
                LocalWorldStore.deleteLocalWorld(worldDir)
                refreshWorldList()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openInMinecraft(worldDir: File) {
        val openingDialog = android.app.AlertDialog.Builder(this)
            .setMessage("Opening in Minecraft…")
            .setCancelable(false)
            .create()
        openingDialog.setCanceledOnTouchOutside(false)
        openingDialog.show()

        Thread {
            try {
                val mcworldFile = LocalWorldStore.exportToMcworld(this, worldDir)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", mcworldFile)
                runOnUiThread {
                    openingDialog.dismiss()
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/mcworld")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(intent)
                    } catch (e: Exception) {
                        // no app registered for that exact MIME type — let the user pick from a
                        // generic chooser instead (Minecraft still shows up for .mcworld files)
                        val chooser = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "*/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(Intent.createChooser(chooser, "Open with…"))
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    openingDialog.dismiss()
                    showErrorDialog(this, "Couldn't export to .mcworld", e)
                }
            }
        }.start()
    }

    private fun showImportMenu() {
        android.app.AlertDialog.Builder(this)
            .setItems(arrayOf("Copy from Minecraft", "Import .mcworld / .mctemplate file")) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, ImportFromMinecraftActivity::class.java))
                    1 -> pickFileToImport()
                }
            }
            .show()
    }

    private fun pickFileToImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_CODE_PICK_FILE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_PICK_FILE && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            promptImportName(uri)
        }
    }

    private fun promptImportName(uri: Uri) {
        val guessed = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "world"
        val input = android.widget.EditText(this).apply { setText(guessed) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Name this imported world")
            .setView(input)
            .setPositiveButton("Import") { _, _ ->
                val localName = LocalWorldStore.uniqueLocalName(this, input.text.toString())
                Thread {
                    try {
                        LocalWorldStore.importFromZip(this, uri, localName)
                        LocalWorldStore.writeDisplayName(File(LocalWorldStore.rootDir(this), localName), input.text.toString())
                        runOnUiThread {
                            Toast.makeText(this, "Imported \"$localName\"", Toast.LENGTH_SHORT).show()
                            refreshWorldList()
                        }
                    } catch (e: Exception) {
                        runOnUiThread { showErrorDialog(this, "Import failed", e) }
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        val introItem = menu.add(0, MENU_ITEM_ALWAYS_PLAY_INTRO, 0, "Always play the intro")
        introItem.setCheckable(true)
        introItem.setChecked(IntroActivityState.shouldPlayIntro(this))
        introItem.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == MENU_ITEM_ALWAYS_PLAY_INTRO) {
            val enabled = !IntroActivityState.shouldPlayIntro(this)
            IntroActivityState.setAlwaysPlayIntro(this, enabled)
            item.isChecked = enabled
            Toast.makeText(
                this,
                if (enabled) "Always play the intro: ON" else "Always play the intro: OFF",
                Toast.LENGTH_SHORT
            ).show()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    companion object {
        private const val REQUEST_CODE_PICK_FILE = 2001
        private const val MENU_ITEM_ALWAYS_PLAY_INTRO = 1
    }
}
