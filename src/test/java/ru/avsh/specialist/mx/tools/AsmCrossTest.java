package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Проверка по реальным исходникам в двух синтаксисах i80808 и Z80.
 *
 * @author AVSh
 */
public class AsmCrossTest {
    private static final Charset KOI8 = Charset.forName("koi8-r");
    private static final String RESOURCE_DIR = "src" + "/" + "test" + "/" + "resources" + "/" + "asm";

    private static void crossTest(final @NotNull String asmI8080,
                                  final @NotNull String asmZ80  ,
                                  final          int    origin  ) throws Exception {

        final Path sourceI8080 = Paths.get(RESOURCE_DIR, asmI8080);
        final Path sourceZ80   = Paths.get(RESOURCE_DIR, asmZ80  );

        final AsmResult resultI8080 = Asm8080.assemble(AsmLexer.loadText(
                Files.readAllBytes(sourceI8080), KOI8, sourceI8080.toString()), KOI8);
        final AsmResult resultZ80  =   AsmZ80.assemble(AsmLexer.loadText(
                Files.readAllBytes(sourceZ80  ), KOI8, sourceI8080.toString()), KOI8);

        assertTrue(resultI8080.isOk(), () -> resultI8080.getErrors().toString());
        assertTrue(  resultZ80.isOk(), () ->   resultZ80.getErrors().toString());

        assertEquals(origin, resultI8080.getOrigin());
        assertEquals(origin,   resultZ80.getOrigin());

        assertArrayEquals(resultI8080.getImage(), resultZ80.getImage());
    }

    @Test
    void testASM() throws Exception {
        crossTest("ASM.ASM", "ASM.Z80", 0x100);
    }

    @Test
    void testCPM22() throws Exception {
        crossTest("CPM22.ASM", "CPM22.Z80", 0xDC00);
    }
}
