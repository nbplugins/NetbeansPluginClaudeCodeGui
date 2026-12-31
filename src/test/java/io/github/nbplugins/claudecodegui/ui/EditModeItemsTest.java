package io.github.nbplugins.claudecodegui.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.nbplugins.claudecodegui.model.EditMode;
import javax.swing.JComboBox;
import org.junit.jupiter.api.Test;

class EditModeItemsTest {

    @Test
    void defaultItems() {
        JComboBox<String> combo = EditModeItems.createCombo();
        assertEquals(4, combo.getItemCount());
        assertEquals(EditMode.PLAN, EditModeItems.modeAt(combo, 0));
        assertEquals(EditMode.AUTO, EditModeItems.modeAt(combo, 3));
        assertNull(EditModeItems.modeAt(combo, 4));
        assertNull(EditModeItems.modeAt(combo, -1));
    }

    @Test
    void hidingPlanShiftsIndexes() {
        JComboBox<String> combo = EditModeItems.createCombo();
        EditModeItems.setPlanVisible(combo, false);
        EditModeItems.setPlanVisible(combo, false);
        assertEquals(3, combo.getItemCount());
        assertEquals(-1, EditModeItems.indexOf(combo, EditMode.PLAN));
        assertEquals(0, EditModeItems.indexOf(combo, EditMode.DEFAULT));
        assertEquals(EditMode.DEFAULT, EditModeItems.modeAt(combo, combo.getSelectedIndex()));
    }

    @Test
    void restoringPlanPutsItFirstAndKeepsSelection() {
        JComboBox<String> combo = EditModeItems.createCombo();
        EditModeItems.setPlanVisible(combo, false);
        combo.setSelectedIndex(EditModeItems.indexOf(combo, EditMode.ACCEPT_EDITS));
        EditModeItems.setPlanVisible(combo, true);
        assertEquals(0, EditModeItems.indexOf(combo, EditMode.PLAN));
        assertEquals(EditMode.ACCEPT_EDITS, EditModeItems.modeAt(combo, combo.getSelectedIndex()));
    }

    @Test
    void bypassIsFoundWithAndWithoutPlan() {
        JComboBox<String> combo = EditModeItems.createCombo();
        combo.addItem(EditModeItems.label(EditMode.BYPASS_PERMISSIONS));
        assertEquals(4, EditModeItems.indexOf(combo, EditMode.BYPASS_PERMISSIONS));
        EditModeItems.setPlanVisible(combo, false);
        assertEquals(3, EditModeItems.indexOf(combo, EditMode.BYPASS_PERMISSIONS));
    }
}
