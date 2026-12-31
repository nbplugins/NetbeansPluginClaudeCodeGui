package io.github.nbplugins.claudecodegui.ui;

import io.github.nbplugins.claudecodegui.model.EditMode;
import javax.swing.JComboBox;

/**
 * Items of the edit mode combo. "Plan Mode" and "Bypass Permissions" may be absent,
 * so modes are matched by label rather than by position.
 */
final class EditModeItems {

    private static final EditMode[] VALUES = {EditMode.PLAN, EditMode.DEFAULT,
            EditMode.ACCEPT_EDITS, EditMode.AUTO, EditMode.BYPASS_PERMISSIONS};
    private static final String[] LABELS = {"Plan Mode", "Ask on Edit",
            "Accept on Edit", "Auto Mode", "Bypass Permissions"};

    private EditModeItems() {}

    /** Creates a combo with every mode except bypass-permissions. */
    static JComboBox<String> createCombo() {
        JComboBox<String> combo = new JComboBox<>();
        for (int i = 0; i < VALUES.length; i++) {
            if (VALUES[i] != EditMode.BYPASS_PERMISSIONS) combo.addItem(LABELS[i]);
        }
        return combo;
    }

    /** Returns the label of {@code mode}. */
    static String label(EditMode mode) {
        for (int i = 0; i < VALUES.length; i++) {
            if (VALUES[i] == mode) return LABELS[i];
        }
        throw new IllegalArgumentException("Unknown mode: " + mode);
    }

    /** Returns the mode at {@code idx}, or {@code null} if out of range. */
    static EditMode modeAt(JComboBox<String> combo, int idx) {
        if (idx < 0 || idx >= combo.getItemCount()) return null;
        for (int i = 0; i < LABELS.length; i++) {
            if (LABELS[i].equals(combo.getItemAt(idx))) return VALUES[i];
        }
        return null;
    }

    /** Returns the index of {@code mode} in the combo, or {@code -1} if absent. */
    static int indexOf(JComboBox<String> combo, EditMode mode) {
        for (int i = 0; i < combo.getItemCount(); i++) {
            if (modeAt(combo, i) == mode) return i;
        }
        return -1;
    }

    /** Adds "Plan Mode" as the first item, or removes it. */
    static void setPlanVisible(JComboBox<String> combo, boolean visible) {
        boolean present = indexOf(combo, EditMode.PLAN) >= 0;
        if (visible && !present) {
            combo.insertItemAt(label(EditMode.PLAN), 0);
        } else if (!visible && present) {
            combo.removeItem(label(EditMode.PLAN));
        }
    }
}
