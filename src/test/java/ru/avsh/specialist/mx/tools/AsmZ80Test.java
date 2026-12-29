package ru.avsh.specialist.mx.tools;

import org.junit.jupiter.api.Test;
import ru.avsh.specialist.mx.gui.swing.debugger.disasm.DisAsmResult;
import ru.avsh.specialist.mx.gui.swing.debugger.disasm.DisAsmZ80;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Проверки ассемблера {@link AsmZ80}: формы команд всех групп Z80,
 * раундтрип «код — текст дизассемблера — код», директивы, выражения
 * и диагностика. Недокументированные команды Z80 (SLL, IN F,(C),
 * OUT (C),0, половины IXH/IXL/IYH/IYL) не кодируются и отвергаются.
 *
 * @author AVSh
 */
class AsmZ80Test {

    /** Адрес раундтрипа: выбран произвольно, но фиксирован для воспроизводимости. */
    private static final int ADDRESS = 0x1234;

    private static final String[] REG8  = {"B", "C", "D", "E", "H", "L", "A"};
    private static final    int[] SLOT8 = {0, 1, 2, 3, 4, 5, 7};
    private static final String[] PAIRS = {"BC", "DE", "HL", "SP"};
    private static final String[] CONDS = {"NZ", "Z", "NC", "C", "PO", "PE", "P", "M"};

    // ------------------------------------------------------------------ формы LD

    @Test
    void test_ld_register_forms() {
        for (int d = 0; d < REG8.length; d++) {
            for (int s = 0; s < REG8.length; s++) {
                oneCommand("LD " + REG8[d] + "," + REG8[s], 0x40 | SLOT8[d] << 3 | SLOT8[s]);
            }
        }
        // 0x76 в поле LD r,r' занят HALT: формы «LD (HL),(HL)» нет
        assertTrue(errorsOf("LD (HL),(HL)").stream().anyMatch(s -> s.contains("операнд не подходит")));
    }

    @Test
    void test_ld_immediate_forms() {
        for (int i = 0; i < REG8.length; i++) {
            expectBytes(hex(0x06 | SLOT8[i] << 3, 0x2A), "LD " + REG8[i] + ",2Ah");
        }
        expectBytes("36 2A", "LD (HL),2Ah");
        expectBytes("DD 36 05 2A", "LD (IX+05h),2Ah");
        expectBytes("FD 36 FE 2A", "LD (IY-02h),2Ah");
    }

    @Test
    void test_ld_memory_specials() {
        expectBytes("0A", "LD A,(BC)");
        expectBytes("02", "LD (BC),A");
        expectBytes("1A", "LD A,(DE)");
        expectBytes("12", "LD (DE),A");
        expectBytes("3A 34 12", "LD A,(1234h)");
        expectBytes("32 34 12", "LD (1234h),A");
        expectBytes("2A 34 12", "LD HL,(1234h)");
        expectBytes("22 34 12", "LD (1234h),HL");
        expectBytes("7E", "LD A,(HL)");
        expectBytes("77", "LD (HL),A");
        expectBytes("46", "LD B,(HL)");
        expectBytes("70", "LD (HL),B");
    }

    @Test
    void test_ld_pair_and_index_forms() {
        for (int p = 0; p < 4; p++) {
            expectBytes(hex(0x01 | p << 4, 0x34, 0x12), "LD " + PAIRS[p] + ",1234h");
        }
        // ED-формы с памятью: LD rp,(nn) / LD (nn),rp
        expectBytes("ED 4B 34 12", "LD BC,(1234h)");
        expectBytes("ED 5B 34 12", "LD DE,(1234h)");
        expectBytes("ED 7B 34 12", "LD SP,(1234h)");
        expectBytes("ED 43 34 12", "LD (1234h),BC");
        expectBytes("ED 53 34 12", "LD (1234h),DE");
        expectBytes("ED 73 34 12", "LD (1234h),SP");

        // индексные пары
        expectBytes("DD 21 34 12", "LD IX,1234h");
        expectBytes("FD 21 34 12", "LD IY,1234h");
        expectBytes("DD 2A 34 12", "LD IX,(1234h)");
        expectBytes("FD 2A 34 12", "LD IY,(1234h)");
        expectBytes("DD 22 34 12", "LD (1234h),IX");
        expectBytes("FD 22 34 12", "LD (1234h),IY");

        expectBytes("F9", "LD SP,HL");
        expectBytes("DD F9", "LD SP,IX");
        expectBytes("FD F9", "LD SP,IY");
    }

    @Test
    void test_ld_i_r_registers() {
        expectBytes("ED 47", "LD I,A");
        expectBytes("ED 57", "LD A,I");
        expectBytes("ED 4F", "LD R,A");
        expectBytes("ED 5F", "LD A,R");
        // I/R участвуют только в паре с аккумулятором
        assertTrue(errorsOf("LD B,I").stream().anyMatch(s -> s.contains("LD: операнд не подходит")));
        assertTrue(errorsOf("LD I,B").stream().anyMatch(s -> s.contains("LD: операнд не подходит")));
    }

    // ------------------------------------------------------------------ формы ALU

    @Test
    void test_alu8_register_forms() {
        final String[] alu = {"ADD", "ADC", "SUB", "SBC", "AND", "XOR", "OR", "CP"};
        final int[] base  = {0x80, 0x88, 0x90, 0x98, 0xA0, 0xA8, 0xB0, 0xB8};
        for (int i = 0; i < alu.length; i++) {
            for (int r = 0; r < REG8.length; r++) {
                oneCommand(alu[i] + ' ' + REG8[r], base[i] | SLOT8[r]);
            }
        }
    }

    /** Обе записи: полная с A (как в документации Zilog) и печатная без A. */
    @Test
    void test_alu8_both_syntaxes() {
        expectBytes("90", "SUB B");
        expectBytes("80", "ADD A,B");
        expectBytes("A6", "AND (HL)");
        expectBytes("86", "ADD A,(HL)");
        expectBytes("99", "SBC A,C");
        expectBytes("FE 7F", "CP 7Fh");
        expectBytes("D6 05", "SUB 05h");
        expectBytes("DD AE 05", "XOR (IX+05h)");
        expectBytes("FD B6 FE", "OR (IY-02h)");
    }

    @Test
    void test_alu16_forms() {
        expectBytes("09", "ADD HL,BC");
        expectBytes("39", "ADD HL,SP");
        expectBytes("ED 4A", "ADC HL,BC");
        expectBytes("ED 52", "SBC HL,DE");
        expectBytes("ED 72", "SBC HL,SP");
        expectBytes("DD 09", "ADD IX,BC");
        expectBytes("DD 39", "ADD IX,SP");
        expectBytes("FD 29", "ADD IY,IY");
        // 16-битный второй операнд есть только у ADD/ADC/SBC, и только с HL/IX/IY
        assertTrue(errorsOf("AND HL,BC").stream().anyMatch(s -> s.contains("не регистровая пара")));
        assertTrue(errorsOf("ADC HL,IX").stream().anyMatch(s -> s.contains("не регистровая пара")));
    }

    // ------------------------------------------------------------------ INC/DEC, стек, EX

    @Test
    void test_inc_dec_forms() {
        for (int i = 0; i < REG8.length; i++) {
            expectBytes(hex(0x04 | SLOT8[i] << 3), "INC " + REG8[i]);
            expectBytes(hex(0x05 | SLOT8[i] << 3), "DEC " + REG8[i]);
        }
        expectBytes("34", "INC (HL)");
        expectBytes("35", "DEC (HL)");
        expectBytes("DD 34 05", "INC (IX+05h)");
        expectBytes("FD 35 FE", "DEC (IY-02h)");
        for (int p = 0; p < 4; p++) {
            expectBytes(hex(0x03 | p << 4), "INC " + PAIRS[p]);
            expectBytes(hex(0x0B | p << 4), "DEC " + PAIRS[p]);
        }
        expectBytes("DD 23", "INC IX");
        expectBytes("FD 2B", "DEC IY");
    }

    @Test
    void test_push_pop_ex_forms() {
        final String[] stack = {"BC", "DE", "HL", "AF"};
        for (int p = 0; p < 4; p++) {
            expectBytes(hex(0xC5 | p << 4), "PUSH " + stack[p]);
            expectBytes(hex(0xC1 | p << 4), "POP "  + stack[p]);
        }
        expectBytes("DD E5", "PUSH IX");
        expectBytes("DD E1", "POP IX");
        expectBytes("FD E5", "PUSH IY");
        expectBytes("FD E1", "POP IY");
        // PSW и AF' парами PUSH/POP не являются
        assertTrue(errorsOf("PUSH PSW").stream().anyMatch(s -> s.contains("не пара PUSH/POP")));
        assertTrue(errorsOf("POP AF'").stream().anyMatch(s -> s.contains("не пара PUSH/POP")));

        expectBytes("EB", "EX DE,HL");
        expectBytes("08", "EX AF,AF'");
        expectBytes("08", "EX AF',AF");
        expectBytes("E3", "EX (SP),HL");
        expectBytes("DD E3", "EX (SP),IX");
        expectBytes("FD E3", "EX (SP),IY");
        assertTrue(errorsOf("EX AF,AF").stream().anyMatch(s -> s.contains("операнд не подходит")));
    }

    // ------------------------------------------------------------------ переходы и вызовы

    @Test
    void test_jump_call_conditions() {
        for (int i = 0; i < CONDS.length; i++) {
            expectBytes(hex(0xC2 | i << 3, 0x34, 0x12), "JP " + CONDS[i] + ",1234h");
            expectBytes(hex(0xC4 | i << 3, 0x34, 0x12), "CALL " + CONDS[i] + ",1234h");
            expectBytes(hex(0xC0 | i << 3), "RET " + CONDS[i]);
        }
        expectBytes("C3 34 12", "JP 1234h");
        expectBytes("CD 34 12", "CALL 1234h");
        expectBytes("C9", "RET");
        expectBytes("E9", "JP (HL)");
        expectBytes("DD E9", "JP (IX)");
        expectBytes("FD E9", "JP (IY)");
        assertTrue(errorsOf("JP (IX+05h)").stream().anyMatch(s -> s.contains("не индексный регистр")));
        assertTrue(errorsOf("JP BC").stream().anyMatch(s -> s.contains("операнд не подходит")));
        assertTrue(errorsOf("ADD HL").stream().anyMatch(s -> s.contains("ждал 2 операндов")));
    }

    /**
     * Относительные переходы принимают абсолютную цель (так печатает
     * дизассемблер) и сами считают смещение от конца команды.
     */
    @Test
    void test_relative_jumps() {
        // вперёд: pc=100h, цель 103h, смещение 1
        expectBytes("18 01 00 00", "ORG 100h\nJR lab\nNOP\nlab:NOP");
        // назад: цель до команды, смещение -3 (от конца JR)
        expectBytes("00 18 FD", "ORG 100h\nlab:NOP\nJR lab");
        // DJNZ и JR с условием — та же арифметика
        expectBytes("10 01 00 00", "ORG 100h\nDJNZ lab\nNOP\nlab:NOP");
        expectBytes("20 01 00 00", "ORG 100h\nJR NZ,lab\nNOP\nlab:NOP");
        // границы диапазона: pc=100h => цели 082h (-128) и 181h (+127)
        expectBytes("18 80", "ORG 100h\nJR 82h");
        expectBytes("18 7F", "ORG 100h\nJR 181h");
        assertTrue(errorsOf("ORG 100h\nJR 182h").stream()
                .anyMatch(s -> s.contains("переход за пределы диапазона")));
        assertTrue(errorsOf("ORG 100h\nJR 81h").stream()
                .anyMatch(s -> s.contains("переход за пределы диапазона")));
        // относительный операнд — только адрес, регистр не подходит
        assertTrue(errorsOf("JR NZ").stream().anyMatch(s -> s.contains("операнд не подходит")));
    }

    @Test
    void test_rst_forms() {
        for (int n = 0; n < 8; n++) {
            expectBytes(hex(0xC7 | n << 3), "RST " + n);
        }
        // адресная форма вектора — так печатает дизассемблер
        expectBytes("CF", "RST 8h");
        expectBytes("DF", "RST 24");
        expectBytes("FF", "RST 38h");
        assertTrue(errorsOf("RST 40h").stream().anyMatch(s -> s.contains("RST")));
        assertTrue(errorsOf("RST 3Ah").stream().anyMatch(s -> s.contains("RST")));
    }

    // ------------------------------------------------------------------ порты

    @Test
    void test_port_forms() {
        expectBytes("DB 05", "IN A,(5)");
        expectBytes("DB FF", "IN A,(0FFh)");
        expectBytes("D3 FE", "OUT (0FEh),A");
        // IN r,(C) / OUT (C),r — все 8-битные регистры
        for (int i = 0; i < REG8.length; i++) {
            expectBytes(hex(0xED, 0x40 | SLOT8[i] << 3), "IN " + REG8[i] + ",(C)");
            expectBytes(hex(0xED, 0x41 | SLOT8[i] << 3), "OUT (C)," + REG8[i]);
        }
        assertTrue(errorsOf("IN BC,(C)").stream().anyMatch(s -> s.contains("не 8-битный регистр")));
        assertTrue(errorsOf("IN A,B").stream().anyMatch(s -> s.contains("операнд не подходит")));
    }

    // ------------------------------------------------------------------ CB-набор

    @Test
    void test_cb_shifts() {
        final String[] shift = {"RLC", "RRC", "RL", "RR", "SLA", "SRA", "SRL"};
        final int[] base     = {0x00, 0x08, 0x10, 0x18, 0x20, 0x28, 0x38};
        for (int i = 0; i < shift.length; i++) {
            for (int r = 0; r < REG8.length; r++) {
                expectBytes(hex(0xCB, base[i] | SLOT8[r]), shift[i] + ' ' + REG8[r]);
            }
            expectBytes(hex(0xCB, base[i] | 6), shift[i] + " (HL)");
        }
        expectBytes("DD CB 05 1E", "RR (IX+05h)");
        expectBytes("FD CB FE 06", "RLC (IY-02h)");
    }

    @Test
    void test_cb_bit_ops() {
        for (int b = 0; b < 8; b++) {
            expectBytes(hex(0xCB, 0x40 | b << 3 | 1), "BIT " + b + ",C");
            expectBytes(hex(0xCB, 0x80 | b << 3 | 6), "RES " + b + ",(HL)");
            expectBytes(hex(0xCB, 0xC0 | b << 3 | 7), "SET " + b + ",A");
        }
        expectBytes("DD CB 05 7E", "BIT 7,(IX+05h)");
        expectBytes("CB 89", "RES 1,C");
        expectBytes("FD CB FE FE", "SET 7,(IY-02h)");
        assertTrue(errorsOf("BIT 8,C").stream().anyMatch(s -> s.contains("бит вне 0..7")));
        assertTrue(errorsOf("BIT (HL),C").stream().anyMatch(s -> s.contains("ждал номер бита")));
    }

    // ------------------------------------------------------------------ ED-набор

    @Test
    void test_ed_misc_forms() {
        expectBytes("ED 44", "NEG");
        expectBytes("ED 45", "RETN");
        expectBytes("ED 4D", "RETI");
        expectBytes("ED 46", "IM 0");
        expectBytes("ED 56", "IM 1");
        expectBytes("ED 5E", "IM 2");
        expectBytes("ED 67", "RRD");
        expectBytes("ED 6F", "RLD");
        assertTrue(errorsOf("IM 3").stream().anyMatch(s -> s.contains("IM: режим вне 0..2")));
    }

    @Test
    void test_ed_block_forms() {
        final String[] block = {"LDI", "CPI", "INI", "OUTI", "LDD", "CPD", "IND", "OUTD"};
        final String[] repeated = {"LDIR", "CPIR", "INIR", "OTIR", "LDDR", "CPDR", "INDR", "OTDR"};
        for (int i = 0; i < block.length; i++) {
            // A0..A3 и A8..AB (повторы B0..B3 и B8..BB): вторая половина через 8
            final int base = (i < 4) ? 0 : 8;
            expectBytes(hex(0xED, 0xA0 + base + (i & 3)), block[i]);
            expectBytes(hex(0xED, 0xB0 + base + (i & 3)), repeated[i]);
        }
    }

    @Test
    void test_case_insensitive_mnemonics() {
        expectBytes("CA 34 12", "jp z,1234h");
        expectBytes("78", "ld a,b");
        expectBytes("00", "nop");
        expectBytes("08", "ex af,af'");
    }

    // ------------------------------------------------------------------ зарезервированные имена

    @Test
    void test_reserved_register_names() {
        // метка с двоеточием может совпадать с мнемоникой или регистром
        // (корпус zexall.mac метит секции daa:, neg:, rld:)
        expectBytes("00", "A: NOP");
        expectBytes("00", "LD:NOP");
        // колоночная метка без двоеточия — прежний полный запрет
        assertTrue(errorsOf("B EQU 5").stream().anyMatch(s -> s.contains("неизвестная команда 'B'")));
        // операторы выражений и слова макро-диалекта запрещены и с двоеточием
        assertTrue(errorsOf("NE:NOP").stream().anyMatch(s -> s.contains("зарезервированное имя 'NE'")));
        assertTrue(errorsOf("AND: NOP").stream().anyMatch(s -> s.contains("зарезервированное имя 'AND'")));
        assertTrue(errorsOf("REPT:NOP").stream().anyMatch(s -> s.contains("зарезервированное имя 'REPT'")));
        // регистры в операндах работают, включая двойную роль C
        expectBytes("49", "LD C,C");
        expectBytes("DC 34 12", "CALL C,1234h");
    }

    // ------------------------------------------------------------------ диагностика Z80

    @Test
    void test_z80_diagnostics() {
        // недокументированные команды Z80 не кодируются
        assertTrue(errorsOf("  SLL B").stream().anyMatch(s -> s.contains("неизвестная команда 'SLL'")));
        assertTrue(errorsOf("IN F,(C)").stream().anyMatch(s -> s.contains("не 8-битный регистр 'F'")));
        assertTrue(errorsOf("OUT (C),0").stream().anyMatch(s -> s.contains("не 8-битный регистр '0'")));
        // половины IXH/IXL/IYH/IYL не разбираются как регистры: там, где
        // непосредственное значение законно, имя уходит в выражение
        assertTrue(errorsOf("LD IXH,5h").stream().anyMatch(s -> s.contains("LD: операнд не подходит")));
        assertTrue(errorsOf("PUSH IXH").stream().anyMatch(s -> s.contains("не пара PUSH/POP 'IXH'")));
        assertTrue(errorsOf("INC IYL").stream().anyMatch(s -> s.contains("операнд не подходит 'IYL'")));
        // смещение (IX+d): строгие границы -128..127
        assertTrue(errorsOf("LD A,(IX+80h)").stream()
                .anyMatch(s -> s.contains("смещение вне диапазона")));
        expectBytes("FD 7E 80", "LD A,(IY-80h)");
        expectBytes("DD 7E 7F", "LD A,(IX+7Fh)");
        // 16-битный диапазон
        assertTrue(errorsOf("LD BC,12345h").stream().anyMatch(s -> s.contains("не слово")));
    }

    // ------------------------------------------------------------------ типовая программа

    /** Небольшая связка из разных групп: метки, условия, относительный DJNZ. */
    @Test
    void test_typical_program() {
        expectBytes("F3 31 FE FF AF 7E FE 41 CA 0E 80 23 10 F7 FB C9",
                """
                        ORG 8000h
                        start:
                          DI
                          LD SP,0FFFEh
                          XOR A
                        loop:
                          LD A,(HL)
                          CP 'A'
                          JP Z,done
                          INC HL
                          DJNZ loop
                        done:
                          EI
                          RET""");
    }

    // ------------------------------------------------------------------ раундтрип

    /**
     * Раундтрип «код — текст дизассемблера — код». Основной набор проходит
     * целиком — он весь документирован. В префиксных наборах пропускаются
     * недокументированные коды: дизассемблер печатает их правдоподобными
     * текстами, из которых собирается только канонический код (зеркала NEG
     * как «NEG», зеркала RETN как «RETN», IM 66h/6Eh/76h/7Eh как «IM …»,
     * IN F,(C) как «IN F,(C)») — плюс SLL.
     */
    @Test
    void test_roundtrip_with_disassembler() {
        final DisAsmZ80 dis = new DisAsmZ80();

        // основной набор: все 256 кодов без четырёх префиксов — CB/DD/ED/FD
        // не самостоятельные команды: с чужим «продолжением» они дают то,
        // что разбирает их набор (голый CB 34 печатается как SLL), а их
        // документированные формы целиком покрыты отдельными циклами ниже
        for (int code = 0; code <= 0xFF; code++) {
            if ((code == 0xCB) || (code == 0xDD) || (code == 0xED) || (code == 0xFD)) {
                continue;
            }
            roundTrip(dis, mainBytes(code));
        }
        // CB: сдвиги и битовые операции, кроме строки SLL (30h..37h)
        for (int bt1 = 0; bt1 <= 0xFF; bt1++) {
            if ((bt1 & 0x38) == 0x30) {
                continue;
            }
            roundTrip(dis, new int[]{0xCB, bt1});
        }
        // ED: только документированные коды
        for (final int bt1 : ED_DOCUMENTED) {
            // формы с адресом: ED 4B/5B/7B и ED 43/53/73 — пары rp,(nn)/(nn),rp
            // (HL-коды 6B/63 из списка убраны — канонизируются в 2Ah/22h)
            final boolean memOp = (bt1 & 0xC7) == 0x43;
            roundTrip(dis, memOp ? new int[]{0xED, bt1, 0x34, 0xDA} : new int[]{0xED, bt1});
        }
        // DD/FD: команды с (IX+d)/(IY+d), индексными парами и стеком;
        // исключены HALT под префиксом (печатается без смещения), зеркала
        // с половинами регистров и недокументированный LD IXH,n
        for (final int prefix : new int[]{0xDD, 0xFD}) {
            for (final int bt1 : INDEX_DOCUMENTED) {
                final int len = DisAsmZ80.getCmdLength(new int[]{prefix, bt1});
                if (len == 2) {
                    roundTrip(dis, new int[]{prefix, bt1});
                } else if (len == 3) {
                    roundTrip(dis, new int[]{prefix, bt1, 0x34});
                } else {
                    roundTrip(dis, new int[]{prefix, bt1, 0x34, 0xDA});
                }
            }
            // DD CB d op / FD CB d op: результат в ячейке (IX+d) (слот 6),
            // строка SLL исключена
            for (int bt3 = 0; bt3 <= 0xFF; bt3++) {
                if (((bt3 & 0x07) != 6) || (bt3 == 0x36)) {
                    continue;
                }
                roundTrip(dis, new int[]{prefix, 0xCB, 0x34, bt3});
            }
        }
    }

    private static int[] mainBytes(final int code) {
        final int len = DisAsmZ80.getCmdLength(new int[]{code});
        final int[] out = new int[len];
        out[0] = code;
        if (len >= 2) {
            out[1] = 0x34;
        }
        if (len >= 3) {
            out[2] = 0xDA;
        }
        return out;
    }

    private static void roundTrip(final DisAsmZ80 dis, final int[] cmdBytes) {
        final DisAsmResult disassembled = dis.disAsm(ADDRESS, cmdBytes);
        final String text = disassembled.getText();
        // ORG обязателен: относительные переходы печатаются абсолютной целью
        // и собираются со смещением от собственного адреса команды
        final String line = "ORG 1234h\n" + normalize(text) + '\n';
        final AsmResult result = AsmZ80.assemble(line, StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> "не транслируется: '" + text + "': " + result.getErrors());
        assertEquals(cmdBytes.length, result.getImage().length, () -> "длина: '" + text + "'");
        assertArrayEquals(intToBytes(cmdBytes), result.getImage(), () -> "байты: '" + text + "'");
    }

    /**
     * Дизассемблер печатает числа без суффикса h: байт двумя цифрами
     * (после запятой или в скобках), адрес — четырьмя, смещение (IX+d) —
     * знаком и двумя цифрами величины. Всем им добавляется суффикс.
     */
    private static String normalize(final String text) {
        return text.replaceAll("(?<=,)(?!BC$|DE$)([0-9A-F]{2})(?=$)", "$1h")
                .replaceAll("(?<=[\\s,])([0-9A-F]{4})(?=$|[\\s,])", "$1h")
                .replaceAll("(?<=[(])([0-9A-F]{4})(?=\\))", "$1h")
                // имена регистров из hex-букв (BC, DE) не числа
                .replaceAll("(?<=[(])(?!BC\\)|DE\\))([0-9A-F]{2})(?=\\))", "$1h")
                .replaceAll("(?<=[+-])([0-9A-F]{2})(?=\\))", "$1h")
                // непосредственный байт после пробела («SUB  34»); PUSH BC,
                // POP AF и прочие регистровые пары из hex-букв — не числа
                .replaceAll("(?<=\\s)(?!BC$|DE$|AF$)([0-9A-F]{2})(?=$)", "$1h");
    }

    /**
     * Коды после ED, которые раундтрип обязан собирать: документированный набор.
     * Без 63h/6Bh — ED-формы пары с памятью для HL: ассемблер канонизирует
     * «LD (nn),HL»/«LD HL,(nn)» в короткие 22h/2Ah, и из текста дизассемблера
     * эти коды не воспроизводятся. Остальные пропущенные коды — зеркала
     * (NEG 4Ch и соседние столбцы, RETN 55h/5Dh/65h/6Dh/75h/7Dh,
     * IM 66h/6Eh/76h/7Eh): дизассемблер печатает их каноническими именами,
     * из которых собирается только основной код.
     */
    private static final int[] ED_DOCUMENTED = {
            0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47,
            0x48, 0x49, 0x4A, 0x4B, 0x4D, 0x4F,
            0x50, 0x51, 0x52, 0x53, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x5B, 0x5F,
            0x60, 0x61, 0x62, 0x67, 0x68, 0x69, 0x6A, 0x6F,
            0x72, 0x73, 0x78, 0x79, 0x7A, 0x7B,
            0xA0, 0xA1, 0xA2, 0xA3,
            0xA8, 0xA9, 0xAA, 0xAB,
            0xB0, 0xB1, 0xB2, 0xB3,
            0xB8, 0xB9, 0xBA, 0xBB};

    /**
     * Коды после DD/FD, которые раундтрип обязан собирать: документированный набор.
     * Пропущены половины индексных регистров (INC/DEC IXH/IXL/IYH/IYL и LD IXH,n —
     * недокументированные формы ассемблер не кодирует), HALT под префиксом
     * и команды, на которые префикс не влияет (LD A,n, JP, CALL и т.п.):
     * исполняются как обычные, но из текста с приставкой IX/IY не собираются.
     */
    private static final int[] INDEX_DOCUMENTED = {
            0x09, 0x19, 0x21, 0x22, 0x23, 0x29, 0x2A, 0x2B,
            0x34, 0x35, 0x36, 0x39,
            0x46, 0x4E, 0x56, 0x5E, 0x66, 0x6E, 0x7E,
            0x70, 0x71, 0x72, 0x73, 0x74, 0x75, 0x77,
            0x86, 0x8E, 0x96, 0xA6, 0xAE, 0xB6, 0xBE,
            0xE1, 0xE3, 0xE5, 0xE9, 0xF9};

    private static byte[] intToBytes(final int[] values) {
        final byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    // ------------------------------------------------------------------ директивы и выражения

    @Test
    void test_directives_org_equ() {
        final AsmResult result = AsmZ80.assemble(
                "ORG 0DA00h\nK43:JP q00\nq00:EQU K43+5h\nDW q00\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertEquals(0xDA00, result.getOrigin());
        assertArrayEquals(bytes("C3 05 DA 05 DA"), result.getImage());
        assertEquals(Integer.valueOf(0xDA05), result.getSymbols().get("q00"));
    }

    @Test
    void test_second_org_and_ds() {
        final AsmResult result = AsmZ80.assemble(
                "ORG 100h\nNOP\nDS 3h\nRET\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertArrayEquals(bytes("00 00 00 00 C9"), result.getImage());

        final AsmResult chained = AsmZ80.assemble(
                "ORG 100h\nNOP\nORG 101h\nRET\n", StandardCharsets.ISO_8859_1);
        assertTrue(chained.isOk(), () -> chained.getErrors().toString());
        assertArrayEquals(bytes("00 C9"), chained.getImage());
    }

    @Test
    void test_hole_is_error() {
        final AsmResult result = AsmZ80.assemble(
                "ORG 100h\nNOP\nORG 300h\nRET\n", StandardCharsets.ISO_8859_1);
        assertFalse(result.isOk());
        assertTrue(result.getErrors().toString().contains("дыр"));
    }

    /** Повторная запись адреса не отвергается, но видна в листинге пометкой. */
    @Test
    void test_overwrite_is_noted_in_listing() {
        final AsmResult result = AsmZ80.assemble(
                "ORG 100h\nlab:\tDB 1\n\tDB 2\n\tORG lab\n\tDB 3\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertArrayEquals(bytes("03 02"), result.getImage());
        assertEquals(1, result.getOverwritten());

        final String overwriteLine = result.getListing().stream()
                .filter(s -> s.contains("DB 3")).findFirst()
                .orElseThrow(() -> new AssertionError("нет строки второй записи"));
        assertTrue(overwriteLine.contains("перезапись 0100h"), overwriteLine::toString);

        final String firstLine = result.getListing().stream()
                .filter(s -> s.contains("DB 1")).findFirst()
                .orElseThrow(() -> new AssertionError("нет строки первой записи"));
        assertFalse(firstLine.contains("перезапись"), firstLine::toString);

        final AsmResult chained = AsmZ80.assemble(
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
        expectBytes("3E FF", "LD A,-1");
        // $ = адрес начала текущей команды
        expectBytes("C3 00 00", "JP $");
        expectBytes("C3 03 01", "ORG 100h\nJP $+3");
        expectBytes("FF", "DB FFh");
        expectBytes("F3 07", "DW 2035D");
        expectBytes("0C", "DB 12d");
        expectBytes("2B", "DB 0101011b");
        expectBytes("05", "DB 101B");
        expectBytes("FF FF", "DW 1111111111111111b");
        expectBytes("12 01 03", "DB 12h,1b,3");
        expectBytes("34 12 01 00 05 00", "DW 1234h,1b,5");
        expectBytes("FE 61", "CP 'asdetfd'");
        expectBytes("16 00", "LD D,''");
        expectBytes("06 41", "LD B,'AB'");
    }

    @Test
    void test_db_strings_and_continuation() {
        final AsmResult one = AsmZ80.assemble(
                "DB 'Copyright (C) 1995, A.V.Shevcov',0h\n", StandardCharsets.ISO_8859_1);
        assertTrue(one.isOk(), () -> one.getErrors().toString());
        assertEquals(32, one.getImage().length);

        final AsmResult two = AsmZ80.assemble(
                "DB 1Fh,\nDB 0Ah,7Fh\n", StandardCharsets.ISO_8859_1);
        assertTrue(two.isOk(), () -> two.getErrors().toString());
        assertArrayEquals(bytes("1F 0A 7F"), two.getImage());

        // смешанный список: элемент с продолжением после кавычки — выражение,
        // чистая строка — как была
        final AsmResult mix = AsmZ80.assemble(
                "DB 'E'+80H,'ND',0Dh\n", StandardCharsets.ISO_8859_1);
        assertTrue(mix.isOk(), () -> mix.getErrors().toString());
        assertArrayEquals(bytes("C5 4E 44 0D"), mix.getImage());

        final AsmResult rus = AsmZ80.assemble("DB 'юа'\n", AsmZ80.KOI8_R);
        assertTrue(rus.isOk(), () -> rus.getErrors().toString());
        assertArrayEquals(new byte[]{(byte) 0xC0, (byte) 0xC1}, rus.getImage());
    }

    // ------------------------------------------------------------------ RAMFOS-сокращения

    @Test
    void test_ramfos_shortcuts() {
        final AsmResult result = AsmZ80.assemble(
                "ORG 100h\nCALL C18\nLD HL,T36\nDB 0C5h\nDW T24\n", StandardCharsets.ISO_8859_1);
        assertTrue(result.isOk(), () -> result.getErrors().toString());
        assertArrayEquals(bytes("CD 18 C8 21 36 F8 C5 24 F8"), result.getImage());

        assertTrue(errorsOf("DB C5\n").stream().anyMatch(s -> s.contains("неизвестный символ")));

        final AsmResult own = AsmZ80.assemble(
                "ORG 100h\nT36:EQU 1234h\nLD HL,T36\nC36:EQU 1234h\nCALL C36\n",
                StandardCharsets.ISO_8859_1);
        assertTrue(own.isOk(), () -> own.getErrors().toString());
        assertArrayEquals(bytes("21 34 12 CD 34 12"), own.getImage());
    }

    // ------------------------------------------------------------------ ошибки

    @Test
    void test_diagnostics() {
        assertTrue(errorsOf("DW 'текст'\n").stream().anyMatch(s -> s.contains("строка в DW")));
        assertTrue(errorsOf("  XXY 1\n").stream().anyMatch(s -> s.contains("неизвестная команда")));
        assertTrue(errorsOf("JP nowhere\n").stream().anyMatch(s -> s.contains("неизвестный символ")));
        assertTrue(errorsOf("lab: NOP\nlab: RET\n").stream().anyMatch(s -> s.contains("повтор имени")));
        assertTrue(errorsOf("ADD\n").stream().anyMatch(s -> s.contains("операндов")));
        assertTrue(errorsOf("LD (HL),(HL)\n").stream().anyMatch(s -> s.contains("операнд не подходит")));
        assertTrue(errorsOf("RST 9h\n").stream().anyMatch(s -> s.contains("RST")));
        assertTrue(errorsOf("LD A,100000000b\n").stream().anyMatch(s -> s.contains("не байт")));
        assertTrue(errorsOf("DB 12b\n").stream().anyMatch(s -> s.contains("неизвестный символ")));
    }

    /** Метка без двоеточия читается только из первой колонки. */
    @Test
    void test_label_without_colon_only_in_first_column() {
        assertTrue(errorsOf("loop:\n  RLAA\n  RET\n").stream()
                .anyMatch(s -> s.contains("неизвестная команда 'RLAA'")));
        final AsmResult code = AsmZ80.assemble(
                "ORG 100h\nloop:  RLCA\n  JP loop\n", StandardCharsets.ISO_8859_1);
        assertTrue(code.isOk(), () -> code.getErrors().toString());
        assertArrayEquals(bytes("07 C3 00 01"), code.getImage());

        final AsmResult bare = AsmZ80.assemble(
                "ORG 100h\nloop NOP\nJP loop\n", StandardCharsets.ISO_8859_1);
        assertTrue(bare.isOk(), () -> bare.getErrors().toString());
        assertArrayEquals(bytes("00 C3 00 01"), bare.getImage());
    }

    private static List<String> errorsOf(final String source) {
        return AsmZ80.assemble(source, StandardCharsets.ISO_8859_1).getErrors();
    }

    // ------------------------------------------------------------------ аудит: ссылки вперёд и окна значений

    @Test
    void test_forward_equ_settles() {
        final AsmResult equToEqu = AsmZ80.assemble(
                "ORG 100h\nVAL EQU BASE+1\nDB VAL\nBASE EQU 5\n", StandardCharsets.ISO_8859_1);
        assertTrue(equToEqu.isOk(), () -> equToEqu.getErrors().toString());
        assertArrayEquals(bytes("06"), equToEqu.getImage());

        final AsmResult equToLabel = AsmZ80.assemble(
                "ORG 100h\nPTR EQU TBL\nDW PTR\nTBL: DB 2\n", StandardCharsets.ISO_8859_1);
        assertTrue(equToLabel.isOk(), () -> equToLabel.getErrors().toString());
        assertArrayEquals(bytes("02 01 02"), equToLabel.getImage());
    }

    @Test
    void test_equ_cycle_still_fails() {
        final List<String> errors = errorsOf("X EQU Y\nY EQU X\n");
        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(s -> s.contains("символ") || s.contains("цикл")),
                errors::toString);
    }

    @Test
    void test_bare_db_dw_error() {
        assertTrue(errorsOf("ORG 100h\nDB\nDW\n").stream().anyMatch(s -> s.contains("операнд")));
        expectBytes("01", "ORG 100h\nDB 1");
    }

    @Test
    void test_empty_list_items_error() {
        assertTrue(errorsOf("DB ,2\n").stream().anyMatch(s -> s.contains("пустой элемент")));
        assertTrue(errorsOf("DB 1,,3\n").stream().anyMatch(s -> s.contains("пустой элемент")));
        assertTrue(errorsOf("DW ,1\n").stream().anyMatch(s -> s.contains("пустой элемент")));
        assertTrue(errorsOf("DB 7,\n").stream().anyMatch(s -> s.contains("запятая")));
        expectBytes("04 05", "DB 4,\nDB 5");
    }

    @Test
    void test_literal_overflow_diagnostics() {
        assertTrue(errorsOf("DB 99999999999\n").stream().anyMatch(s -> s.contains("не помещается")));
        assertTrue(errorsOf("DB FFFFFFFFFFFFh\n").stream().anyMatch(s -> s.contains("не помещается")));
        assertTrue(errorsOf("DW -2147483648\n").stream().anyMatch(s -> s.contains("не помещается")));
        assertTrue(errorsOf("DB 80000000h\n").stream().anyMatch(s -> s.contains("не помещается")));
        assertTrue(errorsOf("DB 7FFFFFFFh\n").stream().anyMatch(s -> s.contains("не байт")));
    }

    @Test
    void test_negative_value_windows() {
        expectBytes("FF", "DB -1");
        expectBytes("80", "DB -128");
        expectBytes("3E FF", "LD A,-1");
        assertTrue(errorsOf("DB -129\n").stream().anyMatch(s -> s.contains("не байт")));
        assertTrue(errorsOf("DB -256\n").stream().anyMatch(s -> s.contains("не байт")));
        expectBytes("00 80", "DW -32768");
        expectBytes("FF FF", "DW -1");
        assertTrue(errorsOf("DW -32769\n").stream().anyMatch(s -> s.contains("не слово")));
        assertTrue(errorsOf("DW -65536\n").stream().anyMatch(s -> s.contains("не слово")));
    }

    @Test
    void test_bad_label_reported_not_thrown() {
        assertTrue(errorsOf("1bad: NOP\n").stream().anyMatch(s -> s.contains("плохое имя")));
    }

    // ------------------------------------------------------------------ кодировка исходника

    @Test
    void test_db_string_uses_selected_charset() {
        final String source = "DB 'юа'\n";
        final Object[][] cases = {
                {AsmZ80.KOI8_R, hex(0xC0, 0xC1)},
                {StandardCharsets.UTF_8, hex(0xD1, 0x8E, 0xD0, 0xB0)},
                {Charset.forName("windows-1251"), hex(0xFE, 0xE0)}};
        for (final Object[] item : cases) {
            final Charset charset = (Charset) item[0];
            final AsmResult result = AsmZ80.assemble(source, charset);
            assertTrue(result.isOk(), () -> charset.name() + ": " + result.getErrors());
            assertArrayEquals(bytes((String) item[1]), result.getImage(), charset::name);
        }
    }

    @Test
    void test_read_source_rejects_bad_bytes() {
        final byte[] utf8 = "DB 'юа'\nNOP\n".getBytes(StandardCharsets.UTF_8);
        final AsmLexer.CliError foreign = assertThrows(AsmLexer.CliError.class,
                () -> AsmLexer.loadText(utf8, AsmZ80.KOI8_R, "a.asm"));
        assertTrue(foreign.getMessage().contains("--enc utf-8"), foreign::getMessage);

        final byte[] truncated = {'N', 'O', 'P', '\n', (byte) 0xD1};
        final AsmLexer.CliError broken = assertThrows(AsmLexer.CliError.class,
                () -> AsmLexer.loadText(truncated, StandardCharsets.UTF_8, "b.asm"));
        assertTrue(broken.getMessage().contains("строке 2"), broken::getMessage);
    }

    @Test
    void test_read_source_accepts_matching_charset() {
        assertEquals("NOP\n", AsmLexer.loadText("NOP\n".getBytes(StandardCharsets.US_ASCII),
                AsmZ80.KOI8_R, "c.asm"));
        assertEquals("DB 'юа'\n", AsmLexer.loadText("DB 'юа'\n".getBytes(AsmZ80.KOI8_R),
                AsmZ80.KOI8_R, "d.asm"));
        assertEquals("NOP\n", AsmLexer.loadText("\uFEFFNOP\n".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8, "e.asm"));
    }

    @Test
    void test_read_source_hints_utf8() {
        final byte[] utf8 = "DB 'юа'\n".getBytes(StandardCharsets.UTF_8);
        final AsmLexer.CliError hint = assertThrows(AsmLexer.CliError.class,
                () -> AsmLexer.loadText(utf8, AsmZ80.KOI8_R, "f.asm"));
        assertTrue(hint.getMessage().contains("--enc utf-8"), hint::getMessage);

        final byte[] koi8 = "DB 'юа'\n".getBytes(AsmZ80.KOI8_R);
        assertEquals("DB 'юа'\n", AsmLexer.loadText(koi8, AsmZ80.KOI8_R, "g.asm"));
    }

    @Test
    void test_z80_parenthesized_expressions_and_quotes() {
        // Арифметическое выражение, начинающееся со скобки, не путается с косвенным (nn)
        expectBytes("3E 09", "LD A, (2 + 1) * 3");
        expectBytes("21 09 01", "ORG 100h\nLD HL, (TBL + 2) + 4\nTBL:");
        // Скобки внутри символьных литералов не сбивают баланс скобок в indirect()
        expectBytes("3A 29 01", "LD A, (100h + ')')");
        expectBytes("DD 7E 28", "LD A, (IX + '(')");
        // Регистр AF' с пробелами и комментариями
        expectBytes("08", "EX AF, AF' ; теневой аккумулятор");
    }

    // ------------------------------------------------------------------ помощники

    /** Одна команда без ORG — образ с адреса 0000h. */
    private static void oneCommand(final String command, final int expectedCode) {
        expectBytes(hex(expectedCode & 0xFFFF), command);
    }

    private static void expectBytes(final String expectedHex, final String source) {
        final AsmResult result = AsmZ80.assemble(source + '\n', StandardCharsets.ISO_8859_1);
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
