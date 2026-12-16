package com.spaimic.nbttool.ui

import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.spaimic.nbttool.nbt.NbtHistory
import com.spaimic.nbttool.nbt.NbtTag
import com.spaimic.nbttool.nbt.NbtIO
import com.spaimic.nbttool.shizuku.LevelDbSession

/** Visual editor for the local player's Bedrock Inventory list. */
class InventoryEditorActivity : AppCompatActivity() {
    private lateinit var inventory: NbtTag.ListTag
    private lateinit var player: NbtTag.Compound
    private lateinit var grid: GridLayout
    private lateinit var status: TextView
    private var changed = false
    private lateinit var originalPlayer: NbtTag.Compound
    private var wasDirtyOnOpen = false
    private var selectedSlot = 0
    private val slotViews = ArrayList<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = LevelDbSession.loadedEntries[PLAYER_KEY] ?: run { finish(); return }
        originalPlayer = copyPlayer(player)
        wasDirtyOnOpen = LevelDbSession.dirtyEntries.contains(PLAYER_KEY)
        inventory = findInventory(player) ?: run {
            Toast.makeText(this, "No Inventory list was found in player data.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        title = "Inventory Editor"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        status = TextView(this).apply {
            text = "Player Inventory • 36 slots"
            textSize = 16f
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(status)
        root.addView(sectionLabel("HOTBAR + MAIN INVENTORY"))
        grid = GridLayout(this).apply { columnCount = 9; rowCount = 4 }
        root.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(4))
        }
        controls.addView(actionButton("Add item") { addItem() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        controls.addView(actionButton("Edit selected") { editSelected() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        controls.addView(actionButton("Clear slot") { clearSelected() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(controls)
        val saveRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        saveRow.addView(actionButton("Save inventory") { saveInventory() }, LinearLayout.LayoutParams(0, dp(50), 1f))
        saveRow.addView(actionButton("Discard") { discardChanges() }, LinearLayout.LayoutParams(0, dp(50), 1f))
        root.addView(saveRow)
        setContentView(ScrollView(this).apply { addView(root) })
        rebuildGrid()
    }

    private fun rebuildGrid() {
        grid.removeAllViews()
        slotViews.clear()
        val entries = entriesBySlot()
        for (slot in 0 until 36) {
            val item = entries[slot]
            val name = item?.let { (it.entries["Name"] as? NbtTag.Str)?.value }.orEmpty()
            val count = item?.let { it.entries["Count"]?.let(::numeric) } ?: 0
            val cell = TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 10f
                maxLines = 3
                text = if (name.isBlank()) slotLabel(slot) + "\n—" else slotLabel(slot) + "\n" + shortName(name) + "\n×" + count
                    else "\${slotLabel(slot)}\\n\${shortName(name)}\\n×$count"
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(if (slot == selectedSlot) 0xFF286B83.toInt() else 0xFF30343A.toInt())
                setPadding(dp(2), dp(4), dp(2), dp(4))
                setOnClickListener { selectedSlot = slot; updateSelection() }
                setOnLongClickListener { selectedSlot = slot; updateSelection(); editSelected(); true }
            }
            val params = GridLayout.LayoutParams().apply {
                width = 0
                height = dp(66)
                columnSpec = GridLayout.spec(slot % 9, 1f)
                rowSpec = GridLayout.spec(slot / 9)
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            grid.addView(cell, params)
            slotViews.add(cell)
        }
        updateSelection()
    }

    private fun updateSelection() {
        val item = entriesBySlot()[selectedSlot]
        val name = item?.let { (it.entries["Name"] as? NbtTag.Str)?.value }.orEmpty()
        status.text = if (name.isBlank()) "Selected slot $selectedSlot • Empty"
            else "Selected slot $selectedSlot • $name"
        slotViews.forEachIndexed { index, view ->
            view.setBackgroundColor(if (index == selectedSlot) 0xFF286B83.toInt() else 0xFF30343A.toInt())
        }
    }

    private fun entriesBySlot(): Map<Int, NbtTag.Compound> {
        val result = LinkedHashMap<Int, NbtTag.Compound>()
        for (tag in inventory.items) {
            val item = tag as? NbtTag.Compound ?: continue
            val slot = (item.entries["Slot"] as? NbtTag.Byte)?.value?.toInt()?.and(0xFF) ?: continue
            val name = (item.entries["Name"] as? NbtTag.Str)?.value
            if (slot in 0..35 && !name.isNullOrBlank()) result[slot] = item
        }
        return result
    }

    private fun addItem() {
        if (entriesBySlot().containsKey(selectedSlot)) {
            Toast.makeText(this, "Choose an empty slot first.", Toast.LENGTH_SHORT).show()
            return
        }
        showItemDialog("Add item to slot $selectedSlot", "minecraft:stone", 1, 0) { name, count, damage ->
            if (name.isBlank() || count !in 1..255) {
                Toast.makeText(this, "Enter an item identifier and count (1–255).", Toast.LENGTH_SHORT).show()
                return@showItemDialog
            }
            NbtHistory.recordBefore(player)
            val item = NbtTag.Compound(linkedMapOf(
                "Name" to NbtTag.Str(name),
                "Count" to NbtTag.Byte(count.toByte()),
                "Damage" to NbtTag.Short(damage.toShort()),
                "Slot" to NbtTag.Byte(selectedSlot.toByte()),
                "tag" to NbtTag.Compound(linkedMapOf())
            ))
            val emptyIndex = inventory.items.indexOfFirst { tag ->
                val c = tag as? NbtTag.Compound
                c != null &&
                    ((c.entries["Slot"] as? NbtTag.Byte)?.value?.toInt()?.and(0xFF) == selectedSlot) &&
                    ((c.entries["Name"] as? NbtTag.Str)?.value.isNullOrBlank())
            }
            if (emptyIndex >= 0) inventory.items[emptyIndex] = item else inventory.items.add(item)
            markChanged()
        }
    }

    private fun editSelected() {
        val item = entriesBySlot()[selectedSlot]
        if (item == null) {
            Toast.makeText(this, "This slot is empty. Use Add item.", Toast.LENGTH_SHORT).show()
            return
        }
        val name = (item.entries["Name"] as? NbtTag.Str)?.value ?: ""
        val count = item.entries["Count"]?.let(::numeric) ?: 1
        val damage = item.entries["Damage"]?.let(::numeric) ?: 0
        showItemDialog("Edit slot $selectedSlot", name, count, damage) { newName, newCount, newDamage ->
            if (newName.isBlank() || newCount !in 1..255) {
                Toast.makeText(this, "Enter a valid item identifier and count (1–255).", Toast.LENGTH_SHORT).show()
                return@showItemDialog
            }
            NbtHistory.recordBefore(player)
            item.entries["Name"] = NbtTag.Str(newName)
            item.entries["Count"] = NbtTag.Byte(newCount.toByte())
            item.entries["Damage"] = NbtTag.Short(newDamage.toShort())
            item.entries["Slot"] = NbtTag.Byte(selectedSlot.toByte())
            markChanged()
        }
    }

    private fun showItemDialog(
        titleText: String, initialName: String, initialCount: Int, initialDamage: Int,
        onApply: (String, Int, Int) -> Unit
    ) {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val name = EditText(this).apply { hint = "minecraft:stone"; setSingleLine(true); setText(initialName) }
        val count = EditText(this).apply {
            hint = "Count (1–255)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(initialCount.toString())
        }
        val damage = EditText(this).apply {
            hint = "Damage"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(initialDamage.toString())
        }
        panel.addView(sectionLabel("ITEM IDENTIFIER"))
        panel.addView(name)
        panel.addView(sectionLabel("STACK COUNT"))
        panel.addView(count)
        panel.addView(sectionLabel("DAMAGE"))
        panel.addView(damage)
        AlertDialog.Builder(this).setTitle(titleText).setView(panel)
            .setPositiveButton("Apply") { _, _ ->
                onApply(
                    name.text.toString().trim(),
                    count.text.toString().toIntOrNull() ?: 0,
                    damage.text.toString().toIntOrNull() ?: 0
                )
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun clearSelected() {
        val item = entriesBySlot()[selectedSlot]
        if (item == null) {
            Toast.makeText(this, "Slot is already empty.", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Clear slot $selectedSlot?")
            .setMessage("Remove the item from this slot?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ ->
                NbtHistory.recordBefore(player)
                inventory.items.remove(item)
                markChanged()
            }.show()
    }

    private fun markChanged() {
        changed = true
        LevelDbSession.markDirty(PLAYER_KEY)
        rebuildGrid()
    }

    private fun saveInventory() {
        try {
            LevelDbSession.saveEntries(listOf(PLAYER_KEY))
            changed = false
            originalPlayer = copyPlayer(player)
            wasDirtyOnOpen = LevelDbSession.dirtyEntries.contains(PLAYER_KEY)
            Toast.makeText(this, "Inventory saved to the local world.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            showErrorDialog("Couldn't save inventory", e)
        }
    }

    override fun onBackPressed() {
        if (!changed) { super.onBackPressed(); return }
        AlertDialog.Builder(this).setTitle("Unsaved inventory changes")
            .setMessage("Save your inventory edits before leaving?")
            .setPositiveButton("Save") { _, _ -> saveInventory(); if (!changed) finish() }
            .setNegativeButton("Discard") { _, _ -> discardChanges() }
            .setNeutralButton("Cancel", null).show()
    }

    private fun copyPlayer(source: NbtTag.Compound): NbtTag.Compound =
        NbtIO.readRootCompoundNoHeader(NbtIO.writeRootCompoundNoHeader(source))

    private fun discardChanges() {
        if (changed) {
            LevelDbSession.loadedEntries[PLAYER_KEY] = copyPlayer(originalPlayer)
            if (!wasDirtyOnOpen) LevelDbSession.dirtyEntries.remove(PLAYER_KEY)
        }
        finish()
    }

    private fun findInventory(root: NbtTag.Compound): NbtTag.ListTag? {
        (root.entries["Inventory"] as? NbtTag.ListTag)?.let { return it }
        fun search(tag: NbtTag): NbtTag.ListTag? = when (tag) {
            is NbtTag.Compound -> (tag.entries["Inventory"] as? NbtTag.ListTag)
                ?: tag.entries.values.firstNotNullOfOrNull(::search)
            is NbtTag.ListTag -> tag.items.firstNotNullOfOrNull(::search)
            else -> null
        }
        return root.entries.values.firstNotNullOfOrNull(::search)
    }

    private fun numeric(tag: NbtTag): Int = when (tag) {
        is NbtTag.Byte -> tag.value.toInt()
        is NbtTag.Short -> tag.value.toInt()
        is NbtTag.Int -> tag.value
        is NbtTag.Long -> tag.value.toInt()
        else -> 0
    }

    private fun shortName(name: String) = name.removePrefix("minecraft:").replace('_', ' ').take(13)
    private fun slotLabel(slot: Int) = if (slot < 9) "H$slot" else "S$slot"
    private fun sectionLabel(text: String) = TextView(this).apply {
        this.text = text
        textSize = 11f
        setPadding(0, dp(8), 0, dp(4))
    }
    private fun actionButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        setOnClickListener { action() }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun showErrorDialog(titleText: String, error: Throwable) {
        AlertDialog.Builder(this).setTitle(titleText)
            .setMessage(error.message ?: error.javaClass.simpleName)
            .setPositiveButton("OK", null).show()
    }

    companion object {
        const val EXTRA_PLAYER_KEY = "player_key"
        private const val PLAYER_KEY = "~local_player"
    }
}
