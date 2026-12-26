package ru.avsh.specialist.mx.tools;

import org.junit.jupiter.api.Test;
import ru.avsh.specialist.mx.gui.swing.debugger.disasm.DisAsmI8080;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Проверки ассемблера {@link Asm8080}.
 *
 * <p>Кросс-проверки по реальным исходникам: Sinclair V3.03 собирается
 * байт-в-байт с эталонным бинарником эмулятора, BIOS CP/M V1.4 — с
 * независимым прототипом (Python-ассемблер той же идеологии), остальные
 * проверки закрепляют формы команд, выражения, директивы и диагностику.</p>
 *
 * @author AVSh
 */
class Asm8080Test {

    private static final Charset KOI8 = Charset.forName("koi8-r");
    /** Каталог ресурсных файлов трансляции относительно корня проекта. */
    private static final String RESOURCE_DIR = "src" + "/" + "test" + "/" + "resources" + "/" + "asm";
    /** Контрольная сумма бинарника BIOS CP/M V1.4 (org 0DA00h, 2546 байтов). */
    private static final String BIOS14_SHA256 =
            "59dc9350cd41af9c46dd9549a8c57532d0846f42e7bbc89f77156f7f9e210293";

    private static final String[] REGS = {"B", "C", "D", "E", "H", "L", "M", "A"};

    // ------------------------------------------------------------------ формы

    @Test
    void test_mov_all_pairs() {
        for (int d = 0; d < 8; d++) {
            for (int s = 0; s < 8; s++) {
                if (d == 6 && s == 6) {
                    continue;
                }
                oneCommand("MOV " + REGS[d] + "," + REGS[s], 0x40 | d << 3 | s);
            }
        }
        assertTrue(errorsOf("MOV M,M").stream().anyMatch(s -> s.contains("MOV M,M")));
    }

    @Test
    void test_alu_register_forms() {
        final String[] alu = {"ADD", "ADC", "SUB", "SBB", "ANA", "XRA", "ORA", "CMP"};
        final int[] base = {0x80, 0x88, 0x90, 0x98, 0xA0, 0xA8, 0xB0, 0xB8};
        for (int i = 0; i < alu.length; i++) {
            for (int r = 0; r < 8; r++) {
                oneCommand(alu[i] + ' ' + REGS[r], base[i] | r);
            }
        }
    }

    @Test
    void test_immediate_forms() {
        final String[] alu = {"ADI", "ACI", "SUI", "SBI", "ANI", "XRI", "ORI", "CPI"};
        final int[] base = {0xC6, 0xCE, 0xD6, 0xDE, 0xE6, 0xEE, 0xF6, 0xFE};
        for (int i = 0; i < alu.length; i++) {
            expectBytes(hex(base[i], 0x2A), alu[i] + " 2Ah");
        }
        for (int r = 0; r < 8; r++) {
            expectBytes(hex(0x06 | r << 3, 0x2A), "MVI " + REGS[r] + ",2Ah");
        }
        expectBytes("D3 2A", "OUT 2Ah");
        expectBytes("DB 2A", "IN  2Ah");
    }

    @Test
    void test_register_pair_forms() {
        final String[] rp = {"B", "D", "H", "SP"};
        for (int p = 0; p < 4; p++) {
            expectBytes(hex(0x01 | p << 4, 0x34, 0x12), "LXI " + rp[p] + ",1234h");
            expectBytes(hex(0x03 | p << 4), "INX " + rp[p]);
            expectBytes(hex(0x0B | p << 4), "DCX " + rp[p]);
            expectBytes(hex(0x09 | p << 4), "DAD " + rp[p]);
            expectBytes(hex(0xC5 | p << 4), "PUSH " + rp2(p));
            expectBytes(hex(0xC1 | p << 4), "POP " + rp2(p));
        }
        expectBytes("02", "STAX B");
        expectBytes("12", "STAX D");
        expectBytes("0A", "LDAX B");
        expectBytes("1A", "LDAX D");
    }

    private static String rp2(final int index) {
        return index == 3 ? "PSW" : new String[]{"B", "D", "H", "PSW"}[index];
    }

    @Test
    void test_inc_dec_forms() {
        for (int r = 0; r < 8; r++) {
            expectBytes(hex(0x04 | r << 3), "INR " + REGS[r]);
            expectBytes(hex(0x05 | r << 3), "DCR " + REGS[r]);
        }
    }

    @Test
    void test_impl_forms() {
        final String[] names = {"NOP", "RLC", "RRC", "RAL", "RAR", "DAA", "CMA", "STC",
                "CMC", "HLT", "DI", "EI", "XCHG", "XTHL", "SPHL", "PCHL"};
        final int[] codes = {0x00, 0x07, 0x0F, 0x17, 0x1F, 0x27, 0x2F, 0x37,
                0x3F, 0x76, 0xF3, 0xFB, 0xEB, 0xE3, 0xF9, 0xE9};
        for (int i = 0; i < names.length; i++) {
            oneCommand(names[i], codes[i]);
        }
    }

    @Test
    void test_jump_call_conditions() {
        final String[] cc = {"NZ", "Z", "NC", "C", "PO", "PE", "P", "M"};
        for (int i = 0; i < cc.length; i++) {
            expectBytes(hex(0xC2 | i << 3, 0x34, 0x12), 'J' + cc[i] + " 1234h");
            expectBytes(hex(0xC4 | i << 3, 0x34, 0x12), 'C' + cc[i] + " 1234h");
            expectBytes(hex(0xC0 | i << 3), 'R' + cc[i]);
        }
        expectBytes("C3 34 12", "JMP  1234h");
        expectBytes("CD 34 12", "CALL 1234h");
        expectBytes("C9", "RET");
        for (int n = 0; n < 8; n++) {
            expectBytes(hex(0xC7 | n << 3), "RST " + n);
        }
        expectBytes("32 34 12", "STA  1234h");
        expectBytes("3A 34 12", "LDA  1234h");
        expectBytes("22 34 12", "SHLD 1234h");
        expectBytes("2A 34 12", "LHLD 1234h");
    }

    @Test
    void test_case_insensitive_mnemonics() {
        // мнемоники полностью без учёта регистра; недокументированные коды
        // (CB, D9, DD, NOP 08h..38h) ассемблер не кодирует — только через DB
        expectBytes("C3 34 12", "jmp 1234h");
        expectBytes("C9", "ret");
        expectBytes("CD 34 12", "call 1234h");
        expectBytes("00", "nop");
        expectBytes("00", "NoP");
    }

    // ------------------------------------------------------------------ раундтрип

    /**
     * Раундтрип «код — текст дизассемблера — код» по всем 256 кодам операций.
     * Тексты недокументированных форм пропускаются: дизассемблер печатает их
     * строчными и по несколько кодов одним текстом (nop, ret, jmp, call),
     * а ассемблер собирает эти мнемоники как документированные команды.
     */
    @Test
    void test_roundtrip_with_disassembler() {
        final DisAsmI8080 dis = new DisAsmI8080();
        final int address = 0x1234;
        for (int code = 0; code <= 0xFF; code++) {
            final int len = DisAsmI8080.getCmdLength(code);
            final int b1 = len >= 2 ? 0x34 : 0;
            final int b2 = len >= 3 ? 0xDA : 0;
            final String text = dis.disAsm(address, new int[]{code, b1, b2}).getText();
            if (text.equals("nop") || text.equals("ret")
                    || text.startsWith("jmp ") || text.startsWith("call ")) {
                continue;
            }
            final String line = normalize(text) + '\n';
            final AsmResult result = Asm8080.assemble(line, StandardCharsets.ISO_8859_1);
            assertTrue(result.isOk(), () -> "не транслируется: '" + text + "': " + result.getErrors());
            assertEquals(len, result.getImage().length, () -> "длина: '" + text + "'");
            final byte[] got = result.getImage();
            assertEquals(code, got[0] & 0xFF, () -> "код операции: '" + text + "'");
            if (len >= 2) {
                assertEquals(b1, got[1] & 0xFF, () -> "операнд 1: '" + text + "'");
            }
            if (len >= 3) {
                assertEquals(b2, got[2] & 0xFF, () -> "операнд 2: '" + text + "'");
            }
        }
    }

    /**
     * Дизассемблер печатает адреса четырьмя hex-цифрами без суффикса, а байтовые
     * операнды MVI — двумя; ассемблеру нужен суффикс 'h'. Суффикс H у OUT/IN и
     * непосредственных АЛУ уже стоит, RST печатается десятично — их замена не
     * затрагивает.
     */
    private static String normalize(final String text) {
        return text.replaceAll("(?<=,)([0-9A-F]{2})(?=$)", "$1h")
                .replaceAll("(?<=[\\s,])([0-9A-F]{4})(?=$|[\\s,])", "$1h");
    }

    // ------------------------------------------------------------------ директивы и выражения

    @Test
    void test_directives_org_equ() {
        final AsmResult result = Asm8080.assemble(
                "ORG 0DA00h\nK43:JMP q00\nq00:EQU K43+5h\nDW q00\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertEquals(0xDA00, result.getOrigin());
        assertArrayEquals(bytes("C3 05 DA 05 DA"), result.getImage());
        assertEquals(Integer.valueOf(0xDA05), result.getSymbols().get("q00"));
    }

    @Test
    void test_second_org_and_ds() {
        final AsmResult result = Asm8080.assemble(
                "ORG 100h\nNOP\nDS 3h\nRET\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertArrayEquals(bytes("00 00 00 00 C9"), result.getImage());

        // второй ORG вплотную — без дыр
        final AsmResult chained = Asm8080.assemble(
                "ORG 100h\nNOP\nORG 101h\nRET\n", StandardCharsets.ISO_8859_1);
        assertTrue(chained.isOk(), () -> chained.getErrors().toString());
        assertArrayEquals(bytes("00 C9"), chained.getImage());
    }

    @Test
    void test_hole_is_error() {
        final AsmResult result = Asm8080.assemble(
                "ORG 100h\nNOP\nORG 300h\nRET\n", StandardCharsets.ISO_8859_1);
        assertFalse(result.isOk());
        assertTrue(result.getErrors().toString().contains("дыр"));
    }

    /** Повторная запись адреса не отвергается, но видна в листинге пометкой. */
    @Test
    void test_overwrite_is_noted_in_listing() {
        final AsmResult result = Asm8080.assemble(
                "ORG 100h\nL:\tDB 1\n\tDB 2\n\tORG L\n\tDB 3\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertArrayEquals(bytes("03 02"), result.getImage());
        assertEquals(1, result.getOverwritten());

        final String overwriteLine = result.getListing().stream()
                .filter(s -> s.contains("DB 3")).findFirst()
                .orElseThrow(() -> new AssertionError("нет строки второй записи"));
        assertTrue(overwriteLine.contains("перезапись 0100h"), overwriteLine::toString);
        // соседняя строка перезаписью не помечена
        final String firstLine = result.getListing().stream()
                .filter(s -> s.contains("DB 1")).findFirst()
                .orElseThrow(() -> new AssertionError("нет строки первой записи"));
        assertFalse(firstLine.contains("перезапись"), firstLine::toString);

        // второй ORG вплотную свободен — пометки нет
        final AsmResult chained = Asm8080.assemble(
                "ORG 100h\nNOP\nORG 101h\nRET\n", StandardCharsets.ISO_8859_1);
        assertTrue(chained.getListing().stream().noneMatch(s -> s.contains("перезапись")),
                chained.getListing()::toString);
        assertEquals(0, chained.getOverwritten());
    }

    @Test
    void test_expressions() {
        expectBytes("0A", "DB 2h*3h+4h");
        expectBytes("1F", "DB 20h-1h");
        expectBytes("0C", "DB (1h+2h)*4h");
        expectBytes("01", "DB 7 MOD 3");
        expectBytes("FF", "DB 0F0h OR 0Fh");
        expectBytes("F0", "DB 0F0h AND 0FFh");
        expectBytes("00", "DB 0F0h XOR 0F0h");
        expectBytes("41", "DB 'A'");
        // элемент DB, у которого после закрывающей кавычки есть продолжение,
        // вычисляется как выражение: 'A'+80h — штатная форма диалекта Zilog
        // (бит-маски клавиш); многосимвольный литерал в выражении даёт первый байт
        expectBytes("C1", "DB 'A'+80h");
        expectBytes("52", "DB \"Q\"+1");
        expectBytes("42", "DB 'AB'+1");
        expectBytes("3E FF", "MVI A,-1");
        // $ = адрес начала текущей команды
        expectBytes("C3 00 00", "JMP $");
        expectBytes("C3 03 01", "ORG 100h\nJMP $+3");
        // символ с буквенным началом и суффиксом h
        expectBytes("FF", "DB FFh");
        // числовые суффиксы TASM: десятичный D и двоичный b (цифры 0/1)
        expectBytes("F3 07", "DW 2035D");
        expectBytes("0C", "DB 12d");
        expectBytes("2B", "DB 0101011b");
        expectBytes("05", "DB 101B");
        expectBytes("FF FF", "DW 1111111111111111b");
        // суффикс b в списке не отнимается у десятичного числа с цифрами 2..9
        expectBytes("12 01 03", "DB 12h,1b,3");
        expectBytes("34 12 01 00 05 00", "DW 1234h,1b,5");
        // символьные литералы по правилам TASM: многосимвольный даёт первый
        // байт, пустой '' — ноль; в строках DB эти правила не действуют
        expectBytes("FE 61", "CPI 'asdetfd'");
        expectBytes("16 00", "MVI D,''");
        expectBytes("06 41", "MVI B,'AB'");
    }

    @Test
    void test_db_strings_and_continuation() {
        final AsmResult one = Asm8080.assemble(
                "DB 'Copyright (C) 1995, A.V.Shevcov',0h\n", StandardCharsets.ISO_8859_1);
        assertTrue(one.isOk(), () -> one.getErrors().toString());
        // 31 символ строки + завершающий байт
        assertEquals(32, one.getImage().length);

        final AsmResult two = Asm8080.assemble(
                "DB 1Fh,\nDB 0Ah,7Fh\n", StandardCharsets.ISO_8859_1);
        assertTrue(two.isOk(), () -> two.getErrors().toString());
        assertArrayEquals(bytes("1F 0A 7F"), two.getImage());

        // смешанный список: элемент с продолжением после кавычки — выражение,
        // чистая строка — как была
        final AsmResult mix = Asm8080.assemble(
                "DB 'E'+80H,'ND',0Dh\n", StandardCharsets.ISO_8859_1);
        assertTrue(mix.isOk(), () -> mix.getErrors().toString());
        assertArrayEquals(bytes("C5 4E 44 0D"), mix.getImage());

        // кириллица через выбранную кодировку исходника
        final AsmResult rus = Asm8080.assemble("DB 'юа'\n", KOI8);
        assertTrue(rus.isOk(), () -> rus.getErrors().toString());
        assertArrayEquals(new byte[]{(byte) 0xC0, (byte) 0xC1}, rus.getImage());
    }

    // ------------------------------------------------------------------ RAMFOS-сокращения

    @Test
    void test_ramfos_shortcuts() {
        final AsmResult result = Asm8080.assemble(
                "ORG 100h\nCALL C18\nLXI H,T36\nDB 0C5h\nDW T24\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertArrayEquals(bytes("CD 18 C8 21 36 F8 C5 24 F8"), result.getImage());

        // однозначное имя (одна цифра) сокращением не является
        assertTrue(errorsOf("DB C5\n").stream().anyMatch(s -> s.contains("неизвестный символ")));

        // явное EQU перекрывает зарезервированное значение
        final AsmResult own = Asm8080.assemble(
                "ORG 100h\nT36:EQU 1234h\nLXI H,T36\nC36:EQU 1234h\nCALL C36\n",
                StandardCharsets.ISO_8859_1);
        assertTrue(own.isOk(), () -> own.getErrors().toString());
        assertArrayEquals(bytes("21 34 12 CD 34 12"), own.getImage());
    }

    // ------------------------------------------------------------------ ошибки

    @Test
    void test_diagnostics() {
        assertTrue(errorsOf("DW 'текст'\n").stream().anyMatch(s -> s.contains("строка в DW")));
        assertTrue(errorsOf("XXY 1\n").stream().anyMatch(s -> s.contains("неизвестная команда")));
        assertTrue(errorsOf("JMP nowhere\n").stream().anyMatch(s -> s.contains("неизвестный символ")));
        assertTrue(errorsOf("a: NOP\na: RET\n").stream().anyMatch(s -> s.contains("повтор имени")));
        assertTrue(errorsOf("ADD\n").stream().anyMatch(s -> s.contains("операндов")));
        assertTrue(errorsOf("MOV M,M\n").stream().anyMatch(s -> s.contains("MOV M,M")));
        assertTrue(errorsOf("RST 9h\n").stream().anyMatch(s -> s.contains("RST")));
        assertTrue(errorsOf("MVI A,100000000b\n").stream().anyMatch(s -> s.contains("не байт")));
        assertTrue(errorsOf("DB 12b\n").stream().anyMatch(s -> s.contains("неизвестный символ")));
    }

    /**
     * Метка без двоеточия читается только из первой колонки. Пока колонка не проверялась, любое
     * неизвестное слово с отступом становилось меткой и команда исчезала молча: {@code RRA}
     * (формы Zilog у нашего набора нет) не дал ни байтов, ни ошибки.
     */
    @Test
    void test_label_without_colon_only_in_first_column() {
        assertTrue(errorsOf("loop:\n  RRA\n  RET\n").stream()
                .anyMatch(s -> s.contains("неизвестная команда 'RRA'")));
        // известная команда с отступом по-прежнему собирается, метка берётся из первой колонки
        final AsmResult code = Asm8080.assemble(
                "ORG 100h\nloop:  RAR\n  JMP loop\n", StandardCharsets.ISO_8859_1);
        assertTrue(code.isOk(), () -> code.getErrors().toString());
        assertArrayEquals(bytes("1F C3 00 01"), code.getImage());

        // метка без двоеточия из первой колонки работает как раньше
        final AsmResult bare = Asm8080.assemble(
                "ORG 100h\nloop NOP\nJMP loop\n", StandardCharsets.ISO_8859_1);
        assertTrue(bare.isOk(), () -> bare.getErrors().toString());
        assertArrayEquals(bytes("00 C3 00 01"), bare.getImage());
    }

    private static List<String> errorsOf(final String source) {
        return Asm8080.assemble(source, StandardCharsets.ISO_8859_1).getErrors();
    }

    // ------------------------------------------------------------------ аудит 2026-12-22

    /** Ссылка вперёд в EQU законна: ошибки промежуточных раундов в итог не попадают. */
    @Test
    void test_forward_equ_settles() {
        final AsmResult equToEqu = Asm8080.assemble(
                "ORG 100h\nVAL EQU BASE+1\nDB VAL\nBASE EQU 5\n", StandardCharsets.ISO_8859_1);
        assertTrue(equToEqu.isOk(), () -> equToEqu.getErrors().toString());
        assertArrayEquals(bytes("06"), equToEqu.getImage());

        // ссылка вперёд на метку: адрес помещается в слово
        final AsmResult equToLabel = Asm8080.assemble(
                "ORG 100h\nPTR EQU TBL\nDW PTR\nTBL: DB 2\n", StandardCharsets.ISO_8859_1);
        assertTrue(equToLabel.isOk(), () -> equToLabel.getErrors().toString());
        assertArrayEquals(bytes("02 01 02"), equToLabel.getImage());
    }

    /** Настоящий цикл EQU по-прежнему не собирается. */
    @Test
    void test_equ_cycle_still_fails() {
        final List<String> errors = errorsOf("X EQU Y\nY EQU X\n");
        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(s -> s.contains("символ") || s.contains("цикл")),
                errors::toString);
    }

    /** DB/DW без операндов — ошибка, а не молча исчезнувшая строка. */
    @Test
    void test_bare_db_dw_error() {
        assertTrue(errorsOf("ORG 100h\nDB\nDW\n").stream().anyMatch(s -> s.contains("операнд")));
        expectBytes("01", "ORG 100h\nDB 1");
    }

    /** Пустые элементы списков и висячая запятая без продолжения — ошибки. */
    @Test
    void test_empty_list_items_error() {
        assertTrue(errorsOf("DB ,2\n").stream().anyMatch(s -> s.contains("пустой элемент")));
        assertTrue(errorsOf("DB 1,,3\n").stream().anyMatch(s -> s.contains("пустой элемент")));
        assertTrue(errorsOf("DW ,1\n").stream().anyMatch(s -> s.contains("пустой элемент")));
        assertTrue(errorsOf("DB 7,\n").stream().anyMatch(s -> s.contains("запятая")));
        // легальное продолжение по-прежнему работает
        expectBytes("04 05", "DB 4,\nDB 5");
    }

    /** Литерал сверх int32 — ассемблерная диагностика, а не NumberFormatException. */
    @Test
    void test_literal_overflow_diagnostics() {
        assertTrue(errorsOf("DB 99999999999\n").stream().anyMatch(s -> s.contains("не помещается")));
        assertTrue(errorsOf("DB FFFFFFFFFFFFh\n").stream().anyMatch(s -> s.contains("не помещается")));
        assertTrue(errorsOf("DW -2147483648\n").stream().anyMatch(s -> s.contains("не помещается")));
        assertTrue(errorsOf("DB 80000000h\n").stream().anyMatch(s -> s.contains("не помещается")));
        // граница int32 разбирается; диапазон байта отсекает её обычной диагностикой
        assertTrue(errorsOf("DB 7FFFFFFFh\n").stream().anyMatch(s -> s.contains("не байт")));
    }

    /** Окна значений как у макроассемблеров Microsoft: байт -128..255, слово -32768..65535. */
    @Test
    void test_negative_value_windows() {
        expectBytes("FF", "DB -1");
        expectBytes("80", "DB -128");
        expectBytes("3E FF", "MVI A,-1");
        assertTrue(errorsOf("DB -129\n").stream().anyMatch(s -> s.contains("не байт")));
        assertTrue(errorsOf("DB -256\n").stream().anyMatch(s -> s.contains("не байт")));
        expectBytes("00 80", "DW -32768");
        expectBytes("FF FF", "DW -1");
        assertTrue(errorsOf("DW -32769\n").stream().anyMatch(s -> s.contains("не слово")));
        assertTrue(errorsOf("DW -65536\n").stream().anyMatch(s -> s.contains("не слово")));
    }

    /** Ошибка в поле метки попадает в общий список, а не выходит исключением из main. */
    @Test
    void test_bad_label_reported_not_thrown() {
        assertTrue(errorsOf("1bad: NOP\n").stream().anyMatch(s -> s.contains("плохое имя")));
    }

    // ------------------------------------------------------------------ кодировка исходника

    /** Кодировка задаёт байты строки в {@code DB}: одна и та же буква — разные коды. */
    @Test
    void test_db_string_uses_selected_charset() {
        final String source = "DB 'юа'\n";
        final Object[][] cases = {
                {Asm8080.KOI8_R, hex(0xC0, 0xC1)},
                {StandardCharsets.UTF_8, hex(0xD1, 0x8E, 0xD0, 0xB0)},
                {Charset.forName("windows-1251"), hex(0xFE, 0xE0)}};
        for (final Object[] item : cases) {
            final Charset charset = (Charset) item[0];
            final AsmResult result = Asm8080.assemble(source, charset);
            assertTrue(result.isOk(), () -> charset.name() + ": " + result.getErrors());
            assertArrayEquals(bytes((String) item[1]), result.getImage(), charset::name);
        }
    }

    /** Файл в UTF-8 под однобайтовой кодировкой не проходит; отказ называет строку. */
    @Test
    void test_read_source_rejects_bad_bytes() {
        final byte[] utf8 = "DB 'юа'\nNOP\n".getBytes(StandardCharsets.UTF_8);
        final AsmLexer.CliError foreign = assertThrows(AsmLexer.CliError.class,
                () -> AsmLexer.loadText(utf8, Asm8080.KOI8_R, "a.asm"));
        assertTrue(foreign.getMessage().contains("--enc utf-8"), foreign::getMessage);

        final byte[] truncated = {'N', 'O', 'P', '\n', (byte) 0xD1};
        final AsmLexer.CliError broken = assertThrows(AsmLexer.CliError.class,
                () -> AsmLexer.loadText(truncated, StandardCharsets.UTF_8, "b.asm"));
        assertTrue(broken.getMessage().contains("строке 2"), broken::getMessage);
    }

    /** Своя кодировка проходит; маркер порядка байтов отрезается. */
    @Test
    void test_read_source_accepts_matching_charset() {
        assertEquals("NOP\n", AsmLexer.loadText("NOP\n".getBytes(StandardCharsets.US_ASCII),
                Asm8080.KOI8_R, "c.asm"));
        assertEquals("DB 'юа'\n", AsmLexer.loadText("DB 'юа'\n".getBytes(Asm8080.KOI8_R),
                Asm8080.KOI8_R, "d.asm"));
        assertEquals("NOP\n", AsmLexer.loadText("\uFEFFNOP\n".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8, "e.asm"));
    }

    /** Отказ подсказывает {@code --enc utf-8}; текст в своей кодировке подсказки не даёт. */
    @Test
    void test_read_source_hints_utf8() {
        final byte[] utf8 = "DB 'юа'\n".getBytes(StandardCharsets.UTF_8);
        final AsmLexer.CliError hint = assertThrows(AsmLexer.CliError.class,
                () -> AsmLexer.loadText(utf8, Asm8080.KOI8_R, "f.asm"));
        assertTrue(hint.getMessage().contains("--enc utf-8"), hint::getMessage);

        final byte[] koi8 = "DB 'юа'\n".getBytes(Asm8080.KOI8_R);
        assertEquals("DB 'юа'\n", AsmLexer.loadText(koi8, Asm8080.KOI8_R, "g.asm"));
    }

    // ------------------------------------------------------------------ реальные исходники

    /**
     * Sinclair v3.03 собирается байт-в-байт с эталоном, принятым живым
     * прогоном эмулятора: origin DD00h, 3938 байтов.
     */
    @Test
    void test_sinclair_v303_matches_reference() throws Exception {
        final Path source = Paths.get(RESOURCE_DIR, "Sinclair_V3.03.ASM");
        final Path reference = Paths.get(RESOURCE_DIR, "Sinclair_V3.03.i80");
        final AsmResult result = Asm8080.assemble(
                AsmLexer.loadText(Files.readAllBytes(source), KOI8, source.toString()), KOI8);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertEquals(0xDD00, result.getOrigin());
        assertArrayEquals(Files.readAllBytes(reference), result.getImage());
    }

    /**
     * BIOS CP/M V1.4 собирается без ошибок; контрольные суммы закреплены от
     * независимого прототипа (тот же результат выдавал Python-ассемблер).
     */
    @Test
    void test_bios_v14_assembles() throws Exception {
        final Path source = Paths.get(RESOURCE_DIR, "biosV1.4.ASM");
        final AsmResult result = Asm8080.assemble(
                AsmLexer.loadText(Files.readAllBytes(source), KOI8, source.toString()), KOI8);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertEquals(0xDA00, result.getOrigin());
        assertEquals(2546, result.getImage().length);
        final byte[] digest = MessageDigest.getInstance("SHA-256").digest(result.getImage());
        assertEquals(BIOS14_SHA256, hexString(digest));
    }

    @Test
    void test_low_high_and_unary_plus() {
        expectBytes("34 12", "DB LOW 1234h, HIGH 1234h");
        expectBytes("05 FE", "DB +5, +-2");
        expectBytes("3E 06 06 01", "ORG 100h\nMVI A, LOW (LBL + 2)\nMVI B, HIGH (LBL + 2)\nLBL:");
        assertTrue(errorsOf("LOW: NOP\n").stream().anyMatch(s -> s.contains("зарезервированное имя")));
        assertTrue(errorsOf("HIGH: NOP\n").stream().anyMatch(s -> s.contains("зарезервированное имя")));
    }

    @Test
    void test_ds_with_fill_byte() {
        expectBytes("2E 2E 2E FF", "DS 3, '.'\nDB 0FFh");
        expectBytes("AA AA", "DEFS 2, 0AAh");
        expectBytes("C9", "DS 0, 55h\nRET");
        assertTrue(errorsOf("DS 1, 2, 3\n").stream().anyMatch(s -> s.contains("операнд")));
        assertTrue(errorsOf("DS 2, 300\n").stream().anyMatch(s -> s.contains("не байт")));
    }

    @Test
    void test_cpm_identifiers_with_special_chars() {
        final AsmResult res = Asm8080.assemble(
                "ORG 100h\n@BDOS EQU 5\n$INIT: LXI H, FCB$DN\n?LOOP: CALL @BDOS\nJMP $INIT\nFCB$DN: DB 0\n",
                StandardCharsets.ISO_8859_1);
        assertTrue(res.isOk(), () -> res.getErrors().toString());
        assertArrayEquals(bytes("21 09 01 CD 05 00 C3 00 01 00"), res.getImage());
        assertEquals(Integer.valueOf(0x0103), res.getSymbols().get("?LOOP"));
    }

    @Test
    void test_continuation_skips_blank_lines_and_comments() {
        final AsmResult res = Asm8080.assemble(
                "DB 1, 2,\n\n; комментарий между строками списка\n   3, 4\n",
                StandardCharsets.ISO_8859_1);
        assertTrue(res.isOk(), () -> res.getErrors().toString());
        assertArrayEquals(bytes("01 02 03 04"), res.getImage());
    }

    // ------------------------------------------------------------------ расширения и рефакторинг

    private static String hexString(final byte[] data) {
        final StringBuilder sb = new StringBuilder(data.length * 2);
        for (final byte b : data) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ помощники

    /** Одна команда без ORG — образ с адреса 0000h. */
    private static void oneCommand(final String command, final int expectedCode) {
        expectBytes(hex(expectedCode), command);
    }

    private static void expectBytes(final String expectedHex, final String source) {
        final AsmResult result = Asm8080.assemble(source + '\n', StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> "'" + source + "': " + result.getErrors());
        assertArrayEquals(bytes(expectedHex), result.getImage(),
                () -> "'" + source + "': ожидалось " + expectedHex);
    }

    private static String hex(final int... values) {
        final StringBuilder sb = new StringBuilder();
        for (final int value : values) {
            if (!sb.isEmpty()) {
                 sb.append(' ');
            }
            sb.append(String.format("%02X", value & 0xFF));
        }
        return sb.toString();
    }

    private static byte[] bytes(final String hexText) {
        final String text = hexText.trim();
        if (text.isEmpty()) {
            return new byte[0];
        }
        final String[] parts = text.split("\\s+");
        final byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }
}
