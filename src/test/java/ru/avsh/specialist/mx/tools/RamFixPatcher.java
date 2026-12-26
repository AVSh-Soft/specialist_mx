// ============================================================================
// RamFixPatcher.java
//
// Патчер ROM «RAMFOS V6.0» для ПК «Специалист MX» (файл spmx.rom, 47104 байт).
// Исправляет дефект: первое сохранение на ПУСТОЙ RAM-диск падает с ошибкой
// «мал диск», потому что ячейка свободного места (D27A) не вычисляется на пути
// маркера 'УУУ' / пустого каталога.
//
// Суть патча:
//   1. Три читателя ячейки D27A заменяются вызовом вычисляющего хелпера
//      (полностью прозрачен по регистрам A/флагам/DE).
//   2. Место под хелпер добывается сокращением печатной подсказки строки
//      статуса; хвост единой печатной строки сдвигается на 18 байт, все
//      живые ссылки внутрь него переписываются.
//
// Патчер работает ТОЛЬКО с оригинальным spmx.rom (V6.0) и проверяет его
// по контрольным точкам перед изменением. Дата-страницы (образ диска)
// не затрагиваются. Повторное применение предотвращено. Оригинал остаётся
// неизменным: результат пишется рядом как spmx-ramfix.rom.
//
// Хранится в тестовых исходниках как разовая утилита; JUnit-проверки
// (контрольные суммы оригинала и результата, отказ на повторном применении
// и на чужих файлах) встроены в этот же файл — из проекта он исключается
// удалением одного файла. Самодостаточен: собирается и вне проекта простым
// javac.
//
// Сборка:  javac RamFixPatcher.java
// Запуск:  java ru.avsh.specialist.mx.tools.RamFixPatcher spmx.rom
//            (результат: spmx-ramfix.rom)
//          java ru.avsh.specialist.mx.tools.RamFixPatcher spmx.rom out.rom
//            (свой путь результата)
// Проверки: bash .gigacode/tmp/runtests.sh ru.avsh.specialist.mx.tools.RamFixPatcher
//
// Только JDK/JRE 8+, без внешних зависимостей. Вывод латиницей — безопасно
// для любых консолей (cp866/cp1251/UTF-8).
// ============================================================================

package ru.avsh.specialist.mx.tools;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.Serial;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class RamFixPatcher {

    // --- геометрия RAMFOS-окна внутри файла spmx.rom ------------------------
    // окно RAMFOS: file 0x1020..0x17FE <-> CPU F800..FFDF
    private static final int FILE_BASE = 0x1020;
    private static final int CPU_BASE  = 0xF800;
    private static final int ROM_SIZE  = 47104;

    // встроенное ПЗУ проекта — каноничный оригинал RAMFOS V6.0 (для JUnit-проверок)
    private static final Path RESOURCE_ROM =
            Paths.get("src", "main", "resources", "data", "spmx.rom");
    /** Контрольная сумма принятого результата v3 (эталон spmx-ramfix.rom). */
    private static final String PATCHED_SHA256 =
            "a9310c7979c8743b22a2db051bf2c4d3959b710aa0539fc8a1e408ebca2871cc";
    /** Контрольная сумма оригинального spmx.rom (V6.0), от которого считает патч. */
    private static final String ORIGINAL_SHA256 =
            "0dbd6e700646fb975de59a0131b1b70b2d034c59162a1ef835539bfb81bfdbe8";

    // --- план патча ----------------------------------------------------------
    private static final int SHIFT = 18;                 // JMP(3) + helper(15)

    private static final int HINT_LO = 0x1503;           // новая подсказка [HINT_LO..HINT_HI), 42 Б
    private static final int HINT_HI = 0x152D;
    private static final int TAIL_LO = 0x153F;           // старый хвост строки [TAIL_LO..TAIL_HI), 63 Б
    private static final int TAIL_HI = 0x157E;
    private static final int NEW_TAIL_LO = TAIL_LO - SHIFT;
    private static final int NEW_NUL     = TAIL_HI - 1 - SHIFT; // новый NUL строки
    private static final int JMP_SITE    = NEW_NUL + 1;         // возврат из FEB2 -> JMP родного кода
    private static final int HELPER_SITE = JMP_SITE + 3;
    private static final int STA_BLOCK   = 0x157E;              // родной STA FFF2..., не трогаем

    private static final String NEW_HINT_TEXT =
            " F1-COPY F2-DEL F5-EDIT F6-DOS F7-DEBUG";

    // хелпер: PUSH PSW / PUSH D / LHLD D274 / XCHG / LHLD C61C / CALL FDBB /
    //         POP D / POP PSW / RET — прозрачен по A, флагам (CY) и DE
    private static final byte[] HELPER = hex("F5D52A74D2EB2A1CC6CDBBFDD1F1C9");

    // читатели ячейки D27A (LHLD D27A) -> CALL <helper>
    private static final int[] READERS = { 0x117C, 0x14A3, 0x1685 };
    private static final byte[] READER_OLD = hex("2A7AD2");
    private static final byte[] READER_NEW = bytes((byte) 0xCD, (byte) (cpuOf(HELPER_SITE) & 0xFF),
            (byte) (cpuOf(HELPER_SITE) >> 8));

    // ссылки внутрь сдвигаемого хвоста: {позиция пары-операнда, опкод, старый операнд}
    // 0x13AD LDA FD29 (писатель free), 0x14D1 STA FD29 (селектор RAM/ROM),
    // 0x14EF LXI D,FD31 (писатель значений шаблона), 0x1478 LXI H,FD58 (допечатка s01)
    private static final int[][] REFS = {
            { 0x13AD, 0x3A, 0x29, 0xFD },
            { 0x14D1, 0x32, 0x29, 0xFD },
            { 0x14EF, 0x11, 0x31, 0xFD },
            { 0x1478, 0x21, 0x58, 0xFD },
    };

    private static final byte[] JMP_STA = bytes((byte) 0xC3,
            (byte) (cpuOf(STA_BLOCK) & 0xFF), (byte) (cpuOf(STA_BLOCK) >> 8));

    // --- простые исключения с англ. выводом (любая консоль) ------------------
    static final class PatchException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 2767192344238946406L;

        PatchException(String message) { super(message); }
    }

    private static void fail(String message) {
        throw new PatchException(message);
    }

    static void main(String[] args) {
        try {
            run(args);
        } catch (PatchException e) {
            System.out.println("ERROR: " + e.getMessage());
            System.exit(2);
        } catch (IOException e) {
            System.out.println("ERROR: i/o failure: " + e.getMessage());
            System.exit(2);
        }
    }

    private static void run(String[] args) throws IOException {
        if (args.length > 2) {
            System.out.println(
                    "usage: java ru.avsh.specialist.mx.tools.RamFixPatcher [original-spmx.rom] [output.rom]");
            System.exit(1);
        }
        File src = new File(args.length > 0 ? args[0] : "src/main/resources/data/spmx.rom");
        File dst;
        if (args.length > 1) {
            dst = new File(args[1]);
        } else {
            File parent = src.getAbsoluteFile().getParentFile();
            dst = new File(parent != null ? parent : new File("."), "spmx-ramfix.rom");
        }

        byte[] sx = Files.readAllBytes(src.toPath());
        byte[] out = apply(sx);

        writeFile(dst, out);

        // --- отчёт ---------------------------------------------------------------
        List<int[]> changed = new ArrayList<>();
        collectRuns(out, sx, changed);
        System.out.println("RAMFOS V6.0 empty-RAM-disk fix v3");
        System.out.println("OK: wrote " + out.length + " bytes -> " + dst);
        System.out.println("hint  : \"" + NEW_HINT_TEXT + "\" @file "
                + hex4(HINT_LO) + ".." + hex4(HINT_HI - 1));
        System.out.println("tail  : file " + hex4(TAIL_LO) + ".." + hex4(TAIL_HI - 1)
                + " -> " + hex4(NEW_TAIL_LO) + ".." + hex4(NEW_NUL)
                + " (NUL @" + hex4(NEW_NUL) + " / CPU " + hex4(cpuOf(NEW_NUL)) + ")");
        System.out.println("jmp   : JMP " + hex4(cpuOf(STA_BLOCK)) + " @file " + hex4(JMP_SITE)
                + "; helper @file " + hex4(HELPER_SITE) + " / CPU " + hex4(cpuOf(HELPER_SITE)));
        StringBuilder sb = new StringBuilder();
        for (int p : READERS) {
            if (!sb.isEmpty()) {
                 sb.append(", ");
            }
            sb.append(hex4(p)).append("(CPU ").append(hex4(cpuOf(p))).append(")");
        }
        System.out.println("readers D27A -> CALL " + hex4(cpuOf(HELPER_SITE)) + ": " + sb);
        StringBuilder rb = new StringBuilder();
        for (int[] ref : REFS) {
            int oldAddr = ((ref[3] & 0xFF) << 8) | (ref[2] & 0xFF);
            if (!rb.isEmpty()) {
                 rb.append(", ");
            }
            rb.append(hex2(ref[1])).append(" ")
              .append(hex4(oldAddr)).append("->").append(hex4(oldAddr - SHIFT))
              .append(" @").append(hex4(ref[0]));
        }
        System.out.println("rewritten refs: " + rb);
        int total = 0;
        for (int[] r : changed) {
            total += r[1] - r[0] + 1;
        }
        System.out.println("changed: " + total + " bytes in " + changed.size() + " runs");
        for (int[] r : changed) {
            System.out.println("  0x" + hex4(r[0]) + "..0x" + hex4(r[1])
                    + " (" + (r[1] - r[0] + 1) + ")");
        }
        System.out.println("original left untouched; enable via SpecialistMX.ini:");
        System.out.println("  [Config]");
        System.out.println("  RomFile=" + dst.getName());
    }

    // Ядро патча: принимает немодифицированный образ, возвращает пропатченный.
    // Вход не изменяется; при любом сомнении бросает PatchException и не даёт
    // результата вовсе (частично пропатченный массив наружу не выходит).
    static byte[] apply(byte[] sx) {
        // --- проверки оригинала: только V6.0 и только не патченный ----------
        if (sx.length != ROM_SIZE) {
            fail("expected " + ROM_SIZE + " bytes, got " + sx.length
                    + " (wrong file or version?)");
        }
        if (eq(sx, READERS[0], READER_NEW)) {
            fail("input already patched; run the patcher on the original spmx.rom");
        }

        // заголовок печатной строки статуса (inline-принт CALL FEB2 @FCDE)
        expect(sx, 0x1501, hex("8B90"), "status line header 8B 90");
        expectAscii(sx, HINT_LO, " F1-COPY F2-DELETE F3-MLOAD F4-MSAVE",
                "original hint text");
        expect(sx, TAIL_LO, hex("8C1F1B59222717938B52"),
                "control codes 8C 1F 1B 59 .. + 'R'");
        expectAscii(sx, TAIL_LO + 9, "RAM_V6.0", "disk marker 'RAM_V6.0'");
        expect(sx, 0x157D, hex("00"), "original NUL of status line");
        expect(sx, STA_BLOCK, hex("32F2FF3E8DC30FC8"),
                "native STA FFF2 / MVI A,8D / JMP C80F block");
        for (int[] ref : REFS) {
            expect(sx, ref[0] - 1, bytes((byte) ref[1]), "opcode " + hex2(ref[1]) + " @file 0x"
                    + hex4(ref[0] - 1));
            expect(sx, ref[0], bytes((byte) ref[2], (byte) ref[3]),
                    "operand " + hex2(ref[3]) + hex2(ref[2]) + " @file 0x" + hex4(ref[0]));
        }
        for (int p : READERS) {
            expect(sx, p, READER_OLD, "LHLD D27A reader @file 0x" + hex4(p));
        }

        // --- сборка -----------------------------------------------------------
        byte[] out = sx.clone();
        byte[] tail = new byte[TAIL_HI - TAIL_LO];
        System.arraycopy(sx, TAIL_LO, tail, 0, tail.length);

        put(out, HINT_LO, paddedHint());
        put(out, NEW_TAIL_LO, tail);                       // хвост со сдвигом -18
        put(out, JMP_SITE, JMP_STA);                       // возврат из FEB2
        put(out, HELPER_SITE, HELPER);
        for (int p : READERS) {
            put(out, p, READER_NEW);                       // LHLD D27A -> CALL helper
        }
        for (int[] ref : REFS) {
            int oldAddr = ((ref[3] & 0xFF) << 8) | (ref[2] & 0xFF);
            int newAddr = oldAddr - SHIFT;                 // считаем только так, руками нельзя
            out[ref[0]]     = (byte) (newAddr & 0xFF);
            out[ref[0] + 1] = (byte) (newAddr >> 8);
        }

        // --- пост-проверки ------------------------------------------------------
        expect(out, 0x1501, hex("8B90"), "status line header kept");
        expect(out, NEW_TAIL_LO, hex("8C1F1B59222717938B52"), "shifted control codes");
        expectAscii(out, NEW_TAIL_LO + 9, "RAM_V6.0", "shifted disk marker");
        for (int i = NEW_TAIL_LO; i < NEW_NUL; i++) {
            if (out[i] == 0) {
                fail("NUL inside printable line @file 0x" + hex4(i));
            }
        }
        expect(out, NEW_NUL, hex("00"), "new NUL of status line");
        expect(out, JMP_SITE, JMP_STA, "JMP to native STA block");
        expect(out, HELPER_SITE, HELPER, "helper body");
        expect(out, STA_BLOCK, hex("32F2FF3E8DC30FC8"), "native STA block untouched");
        for (int p : READERS) {
            expect(out, p, READER_NEW, "reader replaced @file 0x" + hex4(p));
        }

        // вне известных зон ничего менять нельзя
        boolean[] known = new boolean[ROM_SIZE];
        mark(known, HINT_LO, HINT_HI);
        mark(known, NEW_TAIL_LO, HELPER_SITE + HELPER.length);
        for (int p : READERS) {
            mark(known, p, p + READER_NEW.length);
        }
        for (int[] ref : REFS) {
            mark(known, ref[0] - 1, ref[0] + 2);
        }
        for (int i = 0; i < ROM_SIZE; i++) {
            if (out[i] != sx[i] && !known[i]) {
                fail("unexpected change @file 0x" + hex4(i));
            }
        }
        // дата-страницы (образ диска) не должны измениться
        for (int i = 0x1800; i < ROM_SIZE; i++) {
            if (out[i] != sx[i]) {
                fail("data pages changed @file 0x" + hex4(i));
            }
        }
        return out;
    }

    // --- встроенные JUnit-проверки ---------------------------------------------
    // Патч обязан давать ровно тот результат, который был принят владельцем
    // живым прогоном; каноничное ПЗУ и эталон закреплены контрольными суммами.

    @Test
    void test_patchProducesAcceptedArtifact() {
        byte[] sx = requireOriginal();
        byte[] snapshot = sx.clone();

        byte[] out = apply(sx);

        assertEquals(ROM_SIZE, out.length, "размер результата");
        assertEquals(PATCHED_SHA256, sha256(out),
                "результат обязан байт-в-байт совпадать с принятым эталоном spmx-ramfix.rom");
        assertArrayEquals(snapshot, sx, "входной образ не должен изменяться");
    }

    @Test
    void test_repatchingRejected() {
        byte[] out = apply(requireOriginal());

        PatchException e = assertThrows(PatchException.class,
                () -> apply(out), "повторное применение должно отклоняться");
        assertTrue(e.getMessage().contains("already patched"), "текст ошибки: " + e.getMessage());
    }

    @Test
    void test_foreignFilesRejected() {
        PatchException e1 = assertThrows(PatchException.class,
                () -> apply(new byte[12345]), "чужой размер должен отклоняться");
        assertTrue(e1.getMessage().contains("expected " + ROM_SIZE),
                "текст ошибки: " + e1.getMessage());

        byte[] junk = new byte[ROM_SIZE];
        Arrays.fill(junk, (byte) 0xFF);
        PatchException e2 = assertThrows(PatchException.class,
                () -> apply(junk), "файл того же размера, но чужого содержимого");
        assertTrue(e2.getMessage().contains("mismatch"), "текст ошибки: " + e2.getMessage());
    }

    /** Оригинал для проверок: -Dspmx.rom=<путь>, иначе встроенное ПЗУ проекта. */
    private static byte[] requireOriginal() {
        String prop = System.getProperty("spmx.rom");
        Path found;
        if (prop != null && !prop.isEmpty() && Files.isRegularFile(Paths.get(prop))) {
            found = Paths.get(prop);
        } else {
            found = RESOURCE_ROM;
        }
        assumeTrue(Files.isRegularFile(found),
                "оригинальный spmx.rom не найден (" + found + "), проверки пропущены");
        try {
            byte[] sx = Files.readAllBytes(found);
            assertEquals(ORIGINAL_SHA256, sha256(sx),
                    "найденный " + found + " — не оригинальная RAMFOS V6.0"
                            + " (контрольная сумма не сходится)");
            return sx;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(data)) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- служебные -------------------------------------------------------------

    private static void writeFile(File f, byte[] data) throws IOException {
        Files.write(f.toPath(), data);
    }

    private static byte[] paddedHint() {
        byte[] text = NEW_HINT_TEXT.getBytes(StandardCharsets.US_ASCII);
        if (text.length > HINT_HI - HINT_LO) {
            fail("internal: hint text too long: " + text.length);
        }
        byte[] res = new byte[HINT_HI - HINT_LO];
        System.arraycopy(text, 0, res, 0, text.length);
        for (int i = text.length; i < res.length; i++) {
            res[i] = ' ';
        }
        return res;
    }

    private static int cpuOf(int fileOff) {
        return fileOff - FILE_BASE + CPU_BASE;
    }

    private static boolean eq(byte[] data, int off, byte[] pattern) {
        if (off < 0 || off + pattern.length > data.length) {
            return false;
        }
        for (int i = 0; i < pattern.length; i++) {
            if (data[off + i] != pattern[i]) {
                return false;
            }
        }
        return true;
    }

    private static void expect(byte[] data, int off, byte[] pattern, String what) {
        if (!eq(data, off, pattern)) {
            StringBuilder got = new StringBuilder();
            for (int i = 0; i < pattern.length && off + i < data.length; i++) {
                got.append(hex2(data[off + i]));
            }
            fail(what + " mismatch @file 0x" + hex4(off) + ": expected " + hex(pattern)
                    + ", got " + got + " (wrong file or version?)");
        }
    }

    private static void expectAscii(byte[] data, int off, String text, String what) {
        byte[] pattern = text.getBytes(StandardCharsets.US_ASCII);
        if (!eq(data, off, pattern)) {
            StringBuilder got = new StringBuilder();
            for (int i = 0; i < pattern.length && off + i < data.length; i++) {
                char c = (char) (data[off + i] & 0xFF);
                got.append(c >= 32 && c < 127 ? c : '.');
            }
            fail(what + " mismatch @file 0x" + hex4(off) + ": expected \""
                    + text + "\", got \"" + got + "\" (wrong file or version?)");
        }
    }

    private static void put(byte[] data, int off, byte[] src) {
        System.arraycopy(src, 0, data, off, src.length);
    }

    private static void mark(boolean[] known, int lo, int hi) {
        for (int i = lo; i < hi; i++) {
            known[i] = true;
        }
    }

    private static void collectRuns(byte[] a, byte[] b, List<int[]> runs) {
        int start = -1;
        for (int i = 0; i <= a.length; i++) {
            boolean diff = i < a.length && a[i] != b[i];
            if (diff && start < 0) {
                start = i;
            } else if (!diff && start >= 0) {
                runs.add(new int[] { start, i - 1 });
                start = -1;
            }
        }
    }

    private static byte[] hex(String s) {
        String compact = s.replace(" ", "");
        if (compact.length() % 2 != 0) {
            fail("internal: bad hex literal: " + s);
        }
        byte[] res = new byte[compact.length() / 2];
        for (int i = 0; i < res.length; i++) {
            res[i] = (byte) Integer.parseInt(compact.substring(2 * i, 2 * i + 2), 16);
        }
        return res;
    }

    private static byte[] bytes(byte... values) {
        return values;
    }

    private static String hex2(int v) {
        return String.format("%02X", v & 0xFF);
    }

    private static String hex4(int v) {
        return String.format("%04X", v & 0xFFFF);
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(hex2(b));
        }
        return sb.toString();
    }
}
