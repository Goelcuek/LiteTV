package dev.litetv.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import dev.litetv.data.Profile
import dev.litetv.data.Profiles

/** Choosing, adding and protecting profiles. */
object ProfileUi {
    private fun label(p: Profile) = p.name + (if (p.kids) "  (kids)" else "")

    /** "Who's watching?" Calls [onSwitched] after the profile changed. */
    fun pick(a: Activity, onSwitched: () -> Unit) {
        val all = Profiles.all()
        val cur = Profiles.current()
        val labels = all.map { (if (it.id == cur.id) "✓ " else "    ") + label(it) } + "Manage profiles…"
        dev.litetv.ui.GlassAlert.Builder(a).setTitle("Who's watching?")
            .setItems(labels.toTypedArray()) { _, w ->
                if (w == all.size) { manage(a, onSwitched); return@setItems }
                switchTo(a, all[w], onSwitched)
            }.show()
    }

    fun switchTo(a: Activity, p: Profile, onSwitched: () -> Unit) {
        val cur = Profiles.current()
        if (p.id == cur.id) return
        val go = { Profiles.switchTo(p.id); onSwitched() }
        // Leaving a kids profile for a grown-up one needs the PIN.
        if (cur.kids && !p.kids) askPin(a) { go() } else go()
    }

    fun manage(a: Activity, onSwitched: () -> Unit) {
        val cur = Profiles.current()
        val items = arrayOf(
            "Add a profile",
            "Add a kids profile",
            "Rename \"${cur.name}\"",
            "Delete a profile",
            if (!Profiles.hasPin) "Set kids PIN" else "Change kids PIN",
        )
        val gate: (() -> Unit) -> Unit = { f -> if (cur.kids) askPin(a, f) else f() }
        dev.litetv.ui.GlassAlert.Builder(a).setTitle("Profiles")
            .setItems(items) { _, w ->
                when (w) {
                    0 -> gate { Nav.askText(a, "Profile name", "") { n -> Profiles.switchTo(Profiles.add(n, false).id); onSwitched() } }
                    1 -> gate {
                        val add = {
                            Nav.askText(a, "Kids profile name", "") { n ->
                                Profiles.switchTo(Profiles.add(n, true).id)
                                Toast.makeText(a, "Subscribe to the channels this profile may watch (from a grown-up profile, or here before leaving)", Toast.LENGTH_LONG).show()
                                onSwitched()
                            }
                        }
                        if (!Profiles.hasPin) setPin(a) { add() } else add()
                    }
                    2 -> gate { Nav.askText(a, "Rename profile", cur.name) { n -> Profiles.rename(cur.id, n); onSwitched() } }
                    3 -> gate { delete(a, onSwitched) }
                    4 -> gate { setPin(a) {} }
                }
            }.show()
    }

    private fun delete(a: Activity, onSwitched: () -> Unit) {
        val others = Profiles.all().filter { it.id != Profiles.MAIN }
        if (others.isEmpty()) {
            Toast.makeText(a, "The first profile can't be deleted", Toast.LENGTH_SHORT).show(); return
        }
        dev.litetv.ui.GlassAlert.Builder(a).setTitle("Delete which profile?")
            .setItems(others.map { label(it) }.toTypedArray()) { _, w ->
                val p = others[w]
                dev.litetv.ui.GlassAlert.Builder(a).setTitle("Delete \"${p.name}\"?")
                    .setMessage("Its history, subscriptions, playlists and settings are deleted.")
                    .setPositiveButton("Delete") { _, _ -> Profiles.delete(p.id); onSwitched() }
                    .setNegativeButton("Cancel", null).show()
            }.show()
    }

    private fun pinField(a: Activity) = EditText(a).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        hint = "4 digits"
        setSingleLine()
    }

    private var wrong = 0
    private var lockedUntil = 0L

    /** Runs [onOk] if the PIN is right (or no PIN is set). Locks for a minute after 5 wrong tries. */
    fun askPin(a: Activity, onOk: () -> Unit) {
        if (!Profiles.hasPin) { onOk(); return }
        val wait = lockedUntil - android.os.SystemClock.elapsedRealtime()
        if (wait > 0) {
            Toast.makeText(a, "Too many wrong tries. Wait ${wait / 1000 + 1} s.", Toast.LENGTH_SHORT).show(); return
        }
        val f = pinField(a)
        dev.litetv.ui.GlassAlert.Builder(a).setTitle("Enter PIN").setView(f)
            .setPositiveButton("OK") { _, _ ->
                if (Profiles.checkPin(f.text.toString())) { wrong = 0; onOk() }
                else {
                    if (++wrong >= 5) { wrong = 0; lockedUntil = android.os.SystemClock.elapsedRealtime() + 60_000 }
                    Toast.makeText(a, "Wrong PIN", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null).show()
        f.requestFocus()
    }

    fun setPin(a: Activity, onDone: () -> Unit) {
        val f = pinField(a)
        dev.litetv.ui.GlassAlert.Builder(a).setTitle("Choose a PIN")
            .setMessage("Needed to leave a kids profile or change its settings.")
            .setView(f)
            .setPositiveButton("Save") { _, _ ->
                val p = f.text.toString()
                if (p.length < 4) Toast.makeText(a, "Use at least 4 digits", Toast.LENGTH_SHORT).show()
                else { Profiles.setPin(p); Toast.makeText(a, "PIN saved", Toast.LENGTH_SHORT).show(); onDone() }
            }
            .setNegativeButton("Cancel", null).show()
        f.requestFocus()
    }
}
