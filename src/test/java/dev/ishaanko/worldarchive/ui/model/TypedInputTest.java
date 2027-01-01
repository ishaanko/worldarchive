package dev.ishaanko.worldarchive.ui.model;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ishaanko.worldarchive.config.StoragePolicy;
import dev.ishaanko.worldarchive.core.RestoreBackupRequest;
import java.time.LocalDate;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class TypedInputTest {
    @Test
    void theSuggestedRestoreNameIsSafeDatedAndNeverTheOriginalFolder() {
        LocalDate date = LocalDate.of(2026, 9, 22);
        String dated = " - Restored 2026-09-22";

        assertEquals("A_B_ C_" + dated, RestoreName.suggest("A/B: C?", "folder", date));
        assertEquals("Base" + dated + " Copy", RestoreName.suggest("Base", "base - restored 2026-09-22", date));
        String cut = RestoreName.suggest("x".repeat(250), "folder", date);
        assertEquals("x".repeat(RestoreBackupRequest.MAXIMUM_NAME_LENGTH - dated.length()) + dated, cut);
        assertEquals(Optional.empty(), RestoreName.check(cut, "folder"));
    }

    @Test
    void aTypedRestoreNameMustBeANewFolderThatEverySystemCanCreate() {
        assertRefused(RestoreName.Problem.BLANK, "  ");
        assertRefused(RestoreName.Problem.ENDS_WITH_DOT_OR_SPACE, "Copy.");
        assertRefused(RestoreName.Problem.UNSAFE_CHARACTER, "a/b");
        assertRefused(RestoreName.Problem.RESERVED_BY_WINDOWS, "con.txt");
        assertRefused(RestoreName.Problem.RESERVED_BY_WINDOWS, "LPT1");
        assertRefused(RestoreName.Problem.TOO_LONG, "x".repeat(RestoreBackupRequest.MAXIMUM_NAME_LENGTH + 1));
        assertRefused(RestoreName.Problem.SAME_AS_ORIGINAL, "NEW WORLD");
        assertEquals(Optional.empty(), RestoreName.check("New World 2", "New World"));
    }

    @Test
    void aStoragePolicyReadsBackAsTypedAndIsNeverGuessed() {
        StoragePolicy policy = StoragePolicyInput.parse(" 1,5 ", "7", "4", "12").orElseThrow();
        assertEquals(new StoragePolicy(1_610_612_736L, 7, 4, 12), policy);
        assertEquals("1.5", StoragePolicyInput.limitText(policy));
        for (String limit : new String[] {"100", "0.0001", "12.3456"}) {
            assertEquals(limit, StoragePolicyInput.limitText(
                    StoragePolicyInput.parse(limit, "7", "4", "12").orElseThrow()));
        }
        StoragePolicy unlimited = StoragePolicyInput.parse("", "7", "4", "12").orElseThrow();
        assertEquals(0, unlimited.budgetBytes());
        assertEquals("", StoragePolicyInput.limitText(unlimited));

        for (String limit : new String[] {"1.2.3", "-1", "99999"}) {
            assertEquals(Optional.empty(), StoragePolicyInput.parse(limit, "7", "4", "12"), limit);
        }
        assertEquals(Optional.empty(), StoragePolicyInput.parse("1", "seven", "4", "12"));
        assertEquals(Optional.empty(), StoragePolicyInput.parse("1", "7", "-4", "12"));
    }

    private static void assertRefused(RestoreName.Problem problem, String name) {
        assertEquals(Optional.of(problem), RestoreName.check(name, "New World"), name);
    }
}
