package com.spaimic.nbttool.ui

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.spaimic.nbttool.R
import com.spaimic.nbttool.nbt.NbtHistory
import com.spaimic.nbttool.nbt.NbtIO
import com.spaimic.nbttool.nbt.NbtTag
import com.spaimic.nbttool.shizuku.LevelDbSession

/** Bedrock player inventory: slots 0..35, armor 100..103, offhand 150. */
class InventoryEditorActivity : AppCompatActivity() {
    private lateinit var player:NbtTag.Compound
    private lateinit var inventory:NbtTag.ListTag
    private lateinit var ender:NbtTag.ListTag
    private lateinit var original:NbtTag.Compound
    private lateinit var body:LinearLayout
    private lateinit var tabs:LinearLayout
    private lateinit var status:TextView
    private var changed=false
    private var wasDirty=false
    private var section=Section.MAIN
    private var selected=0
    private enum class Section { MAIN, ARMOR, OFFHAND, ENDER }
    private data class Slot(val id:Int,val label:String)
    private val mainSlots=(0..35).map { Slot(it,if(it<9) "Hotbar $it" else "Slot $it") }
    private val armorSlots=listOf(Slot(100,"Helmet"),Slot(101,"Chestplate"),Slot(102,"Leggings"),Slot(103,"Boots"))
    private val offhandSlots=listOf(Slot(150,"Offhand"))
    private val enderSlots=(0..26).map { Slot(it,"Slot $it") }

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        player=LevelDbSession.loadedEntries[PLAYER_KEY] ?: run { finish(); return }
        original=copy(player); wasDirty=LevelDbSession.dirtyEntries.contains(PLAYER_KEY)
        inventory=findList(player,"Inventory") ?: run {
            Toast.makeText(this,"No player Inventory list was found.",Toast.LENGTH_LONG).show(); finish(); return
        }
        ender=player.entries["EnderChestInventory"] as? NbtTag.ListTag
            ?: NbtTag.ListTag(10,mutableListOf()).also { player.entries["EnderChestInventory"]=it }
        title="Inventory Editor"
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(12),dp(8),dp(12),dp(12)) }
        status=TextView(this).apply { textSize=15f; setPadding(0,dp(4),0,dp(8)) }; root.addView(status)
        tabs=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER }; root.addView(tabs)
        body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; root.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        val actions=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        actions.addView(button("Add") { addItem() },LinearLayout.LayoutParams(0,dp(48),1f))
        actions.addView(button("Edit") { editItem() },LinearLayout.LayoutParams(0,dp(48),1f))
        actions.addView(button("Clear") { clearItem() },LinearLayout.LayoutParams(0,dp(48),1f)); root.addView(actions)
        val save=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        save.addView(button("Save") { save() },LinearLayout.LayoutParams(0,dp(50),1f))
        save.addView(button("Discard") { discard() },LinearLayout.LayoutParams(0,dp(50),1f)); root.addView(save)
        setContentView(ScrollView(this).apply { addView(root) }); render()
    }
    private fun slots()=when(section) { Section.MAIN->mainSlots; Section.ARMOR->armorSlots; Section.OFFHAND->offhandSlots; Section.ENDER->enderSlots }
    private fun activeList()=if(section==Section.ENDER) ender else inventory
    private fun slotOf(item:NbtTag.Compound)=(item.entries["Slot"] as? NbtTag.Byte)?.value?.toInt()?.and(255) ?: -1
    private fun itemName(item:NbtTag.Compound)=(item.entries["Name"] as? NbtTag.Str)?.value.orEmpty()
    private fun itemAt(slot:Int)=activeList().items.filterIsInstance<NbtTag.Compound>().firstOrNull { slotOf(it)==slot && itemName(it).isNotBlank() }
    private fun itemCount(item:NbtTag.Compound)=when(val t=item.entries["Count"]) {
        is NbtTag.Byte->t.value.toInt() and 255; is NbtTag.Short->t.value.toInt()
        is NbtTag.Int->t.value; is NbtTag.Long->t.value.toInt(); else->0
    }
    private fun render() {
        tabs.removeAllViews()
        listOf(Section.MAIN to "Main",Section.ARMOR to "Armor",Section.OFFHAND to "Offhand",Section.ENDER to "Ender Chest").forEach { (s,label)->
            tabs.addView(button(label) { section=s; selected=slots().first().id; render() },LinearLayout.LayoutParams(0,dp(44),1f))
        }
        body.removeAllViews()
        val all=slots(); if(all.none { it.id==selected }) selected=all.first().id
        body.addView(TextView(this).apply {
            text=when(section) {
                Section.MAIN->"HOTBAR + MAIN INVENTORY • 36 SLOTS"
                Section.ARMOR->"ARMOR • 4 SLOTS"
                Section.OFFHAND->"OFFHAND"
                Section.ENDER->"ENDER CHEST • 27 SLOTS"
            }; textSize=12f; setPadding(0,dp(10),0,dp(6))
        })
        val cols=if(section==Section.ARMOR) 4 else if(section==Section.OFFHAND) 1 else 9
        val grid=GridLayout(this).apply { columnCount=cols }
        all.forEachIndexed { index,spec->
            val item=itemAt(spec.id)
            val cell=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL; gravity=Gravity.CENTER; setPadding(dp(2),dp(3),dp(2),dp(3))
                setBackgroundColor(if(spec.id==selected) 0xFF286B83.toInt() else 0xFF30343A.toInt())
                setOnClickListener { selected=spec.id; render() }
                setOnLongClickListener { selected=spec.id; editItem(); true }
            }
            val icon=ImageView(this).apply {
                setImageBitmap(materialSymbolFor(item?.let { itemName(it) }))
                scaleType=ImageView.ScaleType.FIT_CENTER
            }
            cell.addView(icon,LinearLayout.LayoutParams(dp(34),dp(34)))
            cell.addView(TextView(this).apply {
                gravity=Gravity.CENTER; textSize=9f; maxLines=2; setTextColor(0xFFFFFFFF.toInt())
                text=if(item==null) "${spec.label}\n—" else "${itemName(item).substringAfter(':').take(12)}\n×${itemCount(item)}"
            },LinearLayout.LayoutParams(-1,dp(30)))
            grid.addView(cell,GridLayout.LayoutParams().apply {
                width=0; height=dp(74); columnSpec=GridLayout.spec(index%cols,1f); rowSpec=GridLayout.spec(index/cols)
                setMargins(dp(2),dp(2),dp(2),dp(2))
            })
        }
        body.addView(grid)
        val s=all.first { it.id==selected }; val item=itemAt(selected)
        status.text=if(item==null) "${s.label} • Empty" else "${s.label} • ${itemName(item)}"
    }
    private fun addItem() {
        if(itemAt(selected)!=null) { Toast.makeText(this,"Choose an empty slot first.",Toast.LENGTH_SHORT).show(); return }
        itemDialog("Add item","minecraft:stone",1,0) { id,n,d->
            if(!valid(id,n)) return@itemDialog
            NbtHistory.recordBefore(player)
            activeList().items.add(NbtTag.Compound(linkedMapOf(
                "Name" to NbtTag.Str(id),"Count" to NbtTag.Byte(n.toByte()),"Damage" to NbtTag.Short(d.toShort()),
                "Slot" to NbtTag.Byte(selected.toByte()),"tag" to NbtTag.Compound(linkedMapOf())
            )))
            markChanged()
        }
    }
    private fun editItem() {
        val item=itemAt(selected) ?: run { Toast.makeText(this,"Slot is empty. Use Add.",Toast.LENGTH_SHORT).show(); return }
        itemDialog("Edit ${itemName(item)}",itemName(item),itemCount(item),number(item.entries["Damage"])) { id,n,d->
            if(!valid(id,n)) return@itemDialog
            NbtHistory.recordBefore(player)
            item.entries["Name"]=NbtTag.Str(id); item.entries["Count"]=NbtTag.Byte(n.toByte())
            item.entries["Damage"]=NbtTag.Short(d.toShort()); item.entries["Slot"]=NbtTag.Byte(selected.toByte())
            markChanged()
        }
    }

    // Google Material Symbols Outlined, bundled locally for offline rendering.
    // Sprite order: diamond, inventory_2, restaurant, shield, construction,
    // category, eco, science, water_drop, landscape, egg, bolt, pets,
    // texture, door_front, grass, star, local_florist, box.
    private val materialSymbolSheet by lazy {
        BitmapFactory.decodeResource(resources, R.drawable.material_symbols_sheet)
    }
    private val materialSymbolCache = mutableMapOf<Int, Bitmap>()

    private fun materialSymbolFor(rawId: String?): Bitmap {
        val id = rawId?.substringAfter(':')?.lowercase().orEmpty()
        val symbol = when {
            id.contains("diamond") || id.contains("emerald") || id.contains("ingot") || id.contains("_ore") -> 0
            id.contains("chest") || id.contains("barrel") || id.contains("shulker") || id.contains("bundle") -> 1
            id.contains("apple") || id.contains("bread") || id.contains("carrot") || id.contains("potato") ||
                id.contains("fish") || id.contains("cooked") || id.contains("stew") || id.contains("meat") -> 2
            id.contains("shield") || id.contains("helmet") || id.contains("chestplate") ||
                id.contains("leggings") || id.contains("boots") -> 3
            id.contains("pickaxe") || id.contains("shovel") || id.contains("axe") ||
                id.contains("hoe") || id.contains("shears") -> 4
            id.contains("sapling") || id.contains("leaves") || id.contains("log") ||
                id.contains("wood") || id.contains("moss") || id.contains("vine") -> 6
            id.contains("potion") || id.contains("bottle") || id.contains("experience") || id.contains("enchant") -> 7
            id.contains("water") || id.contains("bucket") -> 8
            id.contains("map") || id.contains("painting") || id.contains("banner") ||
                id.contains("wool") || id.contains("concrete") || id.contains("terracotta") ||
                id.contains("glass") || id.contains("stone") || id.contains("planks") ||
                id.contains("brick") || id.contains("block") -> 13
            id.contains("spawn_egg") || id.contains("lead") || id.contains("name_tag") -> 12
            id.contains("egg") -> 10
            id.contains("redstone") || id.contains("torch") || id.contains("lantern") || id.contains("glowstone") -> 11
            id.contains("door") || id.contains("trapdoor") || id.contains("fence_gate") -> 14
            id.contains("grass") || id.contains("dirt") || id.contains("sand") ||
                id.contains("gravel") || id.contains("farmland") || id.contains("crop") -> 15
            id.contains("star") -> 16
            id.contains("flower") || id.contains("tulip") || id.contains("rose") || id.contains("daisy") -> 17
            id.contains("boat") || id.contains("minecart") -> 9
            id.contains("crate") || id.contains("box") -> 18
            else -> 5
        }
        return materialSymbolCache.getOrPut(symbol) {
            Bitmap.createBitmap(
                materialSymbolSheet,
                (symbol % 5) * 24,
                (symbol / 5) * 24,
                24,
                24
            )
        }
    }

    private fun itemDialog(titleText:String,initial:String,initialCount:Int,initialDamage:Int,apply:(String,Int,Int)->Unit) {
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(18),dp(4),dp(18),0) }
        val search=EditText(this).apply { hint="Search item ID"; setSingleLine(true) }
        val id=EditText(this).apply { hint="minecraft:item_id"; setSingleLine(true); setText(initial) }
        val amount=EditText(this).apply { hint="Count (1–255)"; inputType=android.text.InputType.TYPE_CLASS_NUMBER; setText(initialCount.toString()) }
        val damage=EditText(this).apply { hint="Damage"; inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED; setText(initialDamage.toString()) }
        val choices=listOf("minecraft:stone","minecraft:dirt","minecraft:cobblestone","minecraft:oak_planks","minecraft:diamond",
            "minecraft:iron_ingot","minecraft:gold_ingot","minecraft:diamond_sword","minecraft:iron_sword","minecraft:netherite_sword",
            "minecraft:diamond_pickaxe","minecraft:iron_pickaxe","minecraft:bow","minecraft:shield","minecraft:elytra",
            "minecraft:totem_of_undying","minecraft:apple","minecraft:golden_apple","minecraft:bread","minecraft:torch",
            "minecraft:ender_pearl","minecraft:ender_chest")
        val adapter=ArrayAdapter(this,android.R.layout.simple_list_item_1,choices.toMutableList())
        val results=ListView(this).apply { this.adapter=adapter; setOnItemClickListener { _,_,pos,_-> id.setText(adapter.getItem(pos)) } }
        search.addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {
                val q=s?.toString().orEmpty().lowercase(); adapter.clear(); adapter.addAll(choices.filter { it.contains(q) }); adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s:Editable?) {}
        })
        panel.addView(TextView(this).apply { text="SEARCH ITEM CATALOG"; textSize=11f }); panel.addView(search)
        panel.addView(results,LinearLayout.LayoutParams(-1,dp(112)))
        panel.addView(TextView(this).apply { text="ITEM IDENTIFIER"; textSize=11f }); panel.addView(id)
        panel.addView(TextView(this).apply { text="STACK COUNT"; textSize=11f }); panel.addView(amount)
        panel.addView(TextView(this).apply { text="DAMAGE"; textSize=11f }); panel.addView(damage)
        AlertDialog.Builder(this).setTitle(titleText).setView(panel).setPositiveButton("Apply") { _,_->
            apply(id.text.toString().trim(),amount.text.toString().toIntOrNull()?:0,damage.text.toString().toIntOrNull()?:0)
        }.setNegativeButton("Cancel",null).show()
    }
    private fun valid(id:String,n:Int):Boolean {
        if(!id.matches(Regex("[a-zA-Z0-9_.-]+:[a-zA-Z0-9_./-]+")) || n !in 1..255) {
            Toast.makeText(this,"Enter a namespaced item ID and count (1–255).",Toast.LENGTH_SHORT).show(); return false
        }; return true
    }
    private fun clearItem() {
        val item=itemAt(selected) ?: run { Toast.makeText(this,"Slot is already empty.",Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this).setTitle("Clear selected slot?").setMessage("Remove ${itemName(item)}?")
            .setNegativeButton("Cancel",null).setPositiveButton("Clear") { _,_->
                NbtHistory.recordBefore(player); activeList().items.remove(item); markChanged()
            }.show()
    }
    private fun markChanged() { changed=true; LevelDbSession.markDirty(PLAYER_KEY); render() }
    private fun save() {
        try {
            LevelDbSession.saveEntries(listOf(PLAYER_KEY)); changed=false; original=copy(player)
            wasDirty=LevelDbSession.dirtyEntries.contains(PLAYER_KEY)
            Toast.makeText(this,"Inventory saved to the local world.",Toast.LENGTH_SHORT).show()
        } catch(e:Exception) { errorDialog("Couldn't save inventory",e) }
    }
    override fun onBackPressed() {
        if(!changed) { super.onBackPressed(); return }
        AlertDialog.Builder(this).setTitle("Unsaved inventory changes").setMessage("Save edits before leaving?")
            .setPositiveButton("Save") { _,_-> save(); if(!changed) finish() }
            .setNegativeButton("Discard") { _,_-> discard() }.setNeutralButton("Cancel",null).show()
    }
    private fun copy(source:NbtTag.Compound)=NbtIO.readRootCompoundNoHeader(NbtIO.writeRootCompoundNoHeader(source))
    private fun discard() {
        if(changed) { LevelDbSession.loadedEntries[PLAYER_KEY]=copy(original); if(!wasDirty) LevelDbSession.dirtyEntries.remove(PLAYER_KEY) }
        finish()
    }
    private fun findList(root:NbtTag.Compound,key:String):NbtTag.ListTag? {
        (root.entries[key] as? NbtTag.ListTag)?.let { return it }
        fun scan(tag:NbtTag):NbtTag.ListTag?=when(tag) {
            is NbtTag.Compound->(tag.entries[key] as? NbtTag.ListTag) ?: tag.entries.values.firstNotNullOfOrNull(::scan)
            is NbtTag.ListTag->tag.items.firstNotNullOfOrNull(::scan)
            else->null
        }
        return root.entries.values.firstNotNullOfOrNull(::scan)
    }
    private fun number(tag:NbtTag?):Int=when(tag) {
        is NbtTag.Byte->tag.value.toInt(); is NbtTag.Short->tag.value.toInt()
        is NbtTag.Int->tag.value; is NbtTag.Long->tag.value.toInt(); else->0
    }
    private fun button(label:String,action:()->Unit)=Button(this).apply { text=label; setOnClickListener { action() } }
    private fun dp(v:Int)=(v*resources.displayMetrics.density).toInt()
    private fun errorDialog(titleText:String,e:Throwable) { AlertDialog.Builder(this).setTitle(titleText).setMessage(e.message?:e.javaClass.simpleName).setPositiveButton("OK",null).show() }
    companion object {
        const val EXTRA_PLAYER_KEY="player_key"
        private const val PLAYER_KEY="~local_player"
    }
}
