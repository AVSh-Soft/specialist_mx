package ru.avsh.specialist.mx.gui.utils;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FileChooserUtilTest {
    @Test
    void allCaseVariants() {
        assertEquals(
                "[*.odi, *.odI, *.oDi, *.oDI, *.Odi, *.OdI, *.ODi, *.ODI]",
                Arrays.toString(FileChooserUtil.allCaseVariants("*.odi")));
    }
}