package io.github.nbplugins.claudecodegui.ui;

import java.io.File;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for {@link CommandPermissionOpener}. */
class CommandPermissionOpenerTest {

    @Test
    void prefersTheSessionOfTheRootOverItsParent() {
        List<File> directories = List.of(new File("/repo"), new File("/repo/subproject"), new File("/other"));
        assertEquals(1, CommandPermissionOpener.closestDirectory("/repo/subproject", directories));
        assertEquals(0, CommandPermissionOpener.closestDirectory("/repo", directories));
        assertEquals(0, CommandPermissionOpener.closestDirectory("/repo/elsewhere", directories));
        assertEquals(-1, CommandPermissionOpener.closestDirectory("/none", directories));
    }

    @Test
    void prefersARunningSessionOverAStoppedTabOfTheDirectory() {
        List<File> directories = List.of(new File("/repo"), new File("/repo"), new File("/repo/sub"));
        List<Boolean> active = List.of(false, true, false);
        assertEquals(1, CommandPermissionOpener.closestSession("/repo", directories, active));
        assertEquals(1, CommandPermissionOpener.closestSession("/repo/sub", directories, active));
        assertEquals(2, CommandPermissionOpener.closestSession("/repo/sub", directories,
                List.of(false, false, false)), "with nothing running a stopped tab still serves");
    }
}
