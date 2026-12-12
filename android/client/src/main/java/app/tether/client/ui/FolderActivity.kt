package app.tether.client.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import app.tether.client.R
import app.tether.client.model.ChatFolder

/**
 * A folder of the Messages list, new or edited ([EXTRA_ID]): its name, the chats in it (ticked; [EXTRA_THREADS] come
 * ticked, from Move on picked chats) and the kinds of chat it takes by itself: contacts, others, unread.
 */
class FolderActivity : Activity() {
    private lateinit var name: EditText
    private val picked = LinkedHashSet<Long>()
    private lateinit var contacts: CheckBox
    private lateinit var others: CheckBox
    private lateinit var unread: CheckBox
    private var editing: ChatFolder? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sort = app.chatSort
        editing = intent.getLongExtra(EXTRA_ID, -1).takeIf { it >= 0 }?.let { id -> sort.folders.firstOrNull { it.id == id } }
        val f = editing
        // Ticked: every chat in it now, also those its kinds (from a contact, unread…) bring in.
        f?.let { fo -> app.state.conversations.filter { fo.has(it.thread, app.state.name(it.address) != null, it.unread) }.forEach { picked += it.thread } }
        intent.getLongArrayExtra(EXTRA_THREADS)?.let { picked += it.toList() }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(col(R.color.background)) }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(10), dp(8), dp(4)) }
        header.addView(iconButton(R.drawable.ic_arrow_back, getString(R.string.back)) { finish() })
        header.addView(label(getString(if (f == null) R.string.folder_new else R.string.folder_edit), size = 19f, bold = true).apply {
            setSingleLine(); setPadding(dp(8), 0, dp(8), 0) }.weight())
        header.addView(button(getString(R.string.save), Look.TEXT) { save() }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = 0 })
        root.addView(header)

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(24)) }
        box.addView(label(getString(R.string.folder_name), R.color.muted, 13f))
        name = EditText(this).apply {
            setText(f?.name.orEmpty()); hint = getString(R.string.folder_name_hint); setSingleLine(); textSize = 18f
            setTextColor(col(R.color.text)); setHintTextColor(col(R.color.muted))
        }
        box.addView(name)

        box.addView(section(R.string.folder_by_type))
        contacts = check(getString(R.string.folder_contacts), f?.contacts == true).also { box.addView(it) }
        others = check(getString(R.string.folder_others), f?.others == true).also { box.addView(it) }
        unread = check(getString(R.string.folder_unread), f?.unread == true).also { box.addView(it) }

        box.addView(section(R.string.folder_include))
        val s = app.state
        val convs = s.conversations
        if (convs.isEmpty()) box.addView(label(getString(R.string.folder_no_chats), R.color.muted, 14f))
        // The chats already in it (or just picked) first, then the rest, newest first.
        for (c in convs.sortedByDescending { it.thread in picked }) {
            val who = s.name(c.address) ?: app.format(c.address)
            box.addView(check(who, c.thread in picked) { on -> if (on) picked += c.thread else picked -= c.thread }.apply {
                // The name in its own direction, beside the box on either side.
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG; textAlignment = View.TEXT_ALIGNMENT_VIEW_START })
        }
        if (f != null) box.addView(button(getString(R.string.folder_delete), Look.TEXT, R.color.bad) {
            AlertDialog.Builder(this).setMessage(getString(R.string.folder_delete_confirm, f.name))
                .setPositiveButton(R.string.delete) { _, _ -> sort.remove(f.id); finish() }
                .setNegativeButton(android.R.string.cancel, null).show()
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(16) })

        root.addView(ScrollView(this).apply { addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        fitSystemBars(root)
    }

    private fun section(text: Int) = label(upper(getString(text)), R.color.accent, 12f, bold = true).apply { setPadding(0, dp(20), 0, dp(4)) }

    private fun check(text: String, on: Boolean, changed: ((Boolean) -> Unit)? = null) = CheckBox(this).apply {
        this.text = text; textSize = 16f; isChecked = on; setTextColor(col(R.color.text))
        buttonTintList = ColorStateList.valueOf(col(R.color.accent))
        minHeight = dp(48); setPadding(dp(8), 0, 0, 0)
        changed?.let { c -> setOnCheckedChangeListener { _, v -> c(v) } }
    }

    private fun save() {
        val n = name.text.toString().trim()
        if (n.isEmpty()) { Toast.makeText(this, R.string.folder_name_needed, Toast.LENGTH_SHORT).show(); return }
        val sort = app.chatSort
        val s = app.state
        val kinds = ChatFolder(0, n, contacts = contacts.isChecked, others = others.isChecked, unread = unread.isChecked)
        // Ticked: picked (unless a kind takes it anyway); unticked although a kind would take it: left out.
        val shown = s.conversations.associateBy { it.thread }
        val threads = picked.filterTo(HashSet()) { t -> shown[t]?.let { !kinds.byKind(s.name(it.address) != null, it.unread) } ?: true }
        val excluded = shown.values.filter { it.thread !in picked && kinds.byKind(s.name(it.address) != null, it.unread) }.mapTo(HashSet()) { it.thread }
        sort.put(kinds.copy(id = editing?.id ?: sort.newId(), name = n.take(30), threads = threads, excluded = excluded))
        finish()
    }

    companion object { const val EXTRA_ID = "id"; const val EXTRA_THREADS = "threads" }
}
