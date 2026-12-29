package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Таблица кодирования команд процессора Zilog NMOS Z80.
 *
 * <p>Каждая запись связывает мнемонику с формой операндов, префиксом
 * (без префикса, {@code CB}, {@code ED}) и базовым байтом кода. Поиск ведётся
 * по имени в верхнем регистре: мнемоники не зависят от регистра исходника.
 * Недокументированные команды Z80 ассемблером не кодируются ({@code SLL},
 * {@code IN F,(C)}, {@code OUT (C),0}, половины регистров IXH/IXL/IYH/IYL,
 * зеркала кодов под префиксами DD/FD) — при необходимости задавайте их
 * через {@code DB}.</p>
 *
 * @author AVSh
 */
public final class AsmZ80OpTable {
    /**
     * Имена регистров, пар, условий и ячеек Z80: ключи разбора операндов в {@link AsmZ80}.
     * Общий дом с таблицей команд исключает расхождение написания.
     */
    static final String REG_B = "B";
    static final String REG_C = "C";
    static final String REG_D = "D";
    static final String REG_E = "E";
    static final String REG_H = "H";
    static final String REG_L = "L";
    static final String REG_A = "A";
    static final String REG_I = "I";
    static final String REG_R = "R";

    static final String REG_BC       = "BC";
    static final String REG_DE       = "DE";
    static final String REG_HL       = "HL";
    static final String REG_SP       = "SP";
    static final String REG_IX       = "IX";
    static final String REG_IY       = "IY";
    static final String REG_AF       = "AF";
    static final String REG_AF_PRIME = "AF'";

    static final String COND_NZ = "NZ";
    static final String COND_Z  = "Z" ;
    static final String COND_NC = "NC";
    static final String COND_PO = "PO";
    static final String COND_PE = "PE";
    static final String COND_P  = "P" ;
    static final String COND_M  = "M" ;

    /** Мнемоники, упоминаемые вне таблицы (диагностика разбора операндов). */
    static final String MN_LD   = "LD";
    static final String MN_JP   = "JP";
    static final String MN_JR   = "JR";
    static final String MN_IN   = "IN";

    private static final int PREFIX_NONE = 0x00;
    private static final int PREFIX_CB   = 0xCB;
    private static final int PREFIX_ED   = 0xED;

    /**
     * Имена, занятые регистрами и условиями: меткой быть не может, иначе
     * разбор операнда был бы неоднозначен ({@code LD B,B} против метки B).
     */
    private static final Set<String> RESERVED_WORDS = new HashSet<>();

    private static final Map<String, Op> TABLE = new HashMap<>();

    static {
        // Префиксные коды после CB для сдвигов и битовых операций
        put("NOP"  , Form.NONE   , PREFIX_NONE, 0x00);
        put("RLCA" , Form.NONE   , PREFIX_NONE, 0x07);
        put("RRCA" , Form.NONE   , PREFIX_NONE, 0x0F);
        put("RLA"  , Form.NONE   , PREFIX_NONE, 0x17);
        put("RRA"  , Form.NONE   , PREFIX_NONE, 0x1F);
        put("DAA"  , Form.NONE   , PREFIX_NONE, 0x27);
        put("CPL"  , Form.NONE   , PREFIX_NONE, 0x2F);
        put("SCF"  , Form.NONE   , PREFIX_NONE, 0x37);
        put("CCF"  , Form.NONE   , PREFIX_NONE, 0x3F);
        put("HALT" , Form.NONE   , PREFIX_NONE, 0x76);
        put("DI"   , Form.NONE   , PREFIX_NONE, 0xF3);
        put("EI"   , Form.NONE   , PREFIX_NONE, 0xFB);
        put("EXX"  , Form.NONE   , PREFIX_NONE, 0xD9);

        // АЛУ с 8-битным операндом: базовые коды r-формы; непосредственный
        // операнд кодируется смещением +46h, ячейки (IX+d)/(IY+d) — префиксом
        // DD/FD и слотом 6
        put("ADD", Form.ALU8, PREFIX_NONE, 0x80);
        put("ADC", Form.ALU8, PREFIX_NONE, 0x88);
        put("SUB", Form.ALU8, PREFIX_NONE, 0x90);
        put("SBC", Form.ALU8, PREFIX_NONE, 0x98);
        put("AND", Form.ALU8, PREFIX_NONE, 0xA0);
        put("XOR", Form.ALU8, PREFIX_NONE, 0xA8);
        put("OR" , Form.ALU8, PREFIX_NONE, 0xB0);
        put("CP" , Form.ALU8, PREFIX_NONE, 0xB8);

        put("INC", Form.INC_DEC, PREFIX_NONE, 0x04);
        put("DEC", Form.INC_DEC, PREFIX_NONE, 0x05);

        put(MN_LD  , Form.LD      , PREFIX_NONE, 0x00);
        put("PUSH", Form.PUSH_POP, PREFIX_NONE, 0xC5);
        put("POP" , Form.PUSH_POP, PREFIX_NONE, 0xC1);
        put("EX"  , Form.EX      , PREFIX_NONE, 0x00);

        put("RET" , Form.RET_CC, PREFIX_NONE, 0xC9);
        put(MN_JP  , Form.JP    , PREFIX_NONE, 0xC3);
        put(MN_JR  , Form.REL   , PREFIX_NONE, 0x18);
        put("DJNZ", Form.REL   , PREFIX_NONE, 0x10);
        put("CALL", Form.CALL  , PREFIX_NONE, 0xCD);
        put("RST" , Form.RST   , PREFIX_NONE, 0xC7);
        put(MN_IN  , Form.PORT  , PREFIX_NONE, 0xDB);
        put("OUT" , Form.PORT  , PREFIX_NONE, 0xD3);

        // CB-набор: сдвиги и битовые операции
        put("RLC", Form.SHIFT  , PREFIX_CB, 0x00);
        put("RRC", Form.SHIFT  , PREFIX_CB, 0x08);
        put("RL" , Form.SHIFT  , PREFIX_CB, 0x10);
        put("RR" , Form.SHIFT  , PREFIX_CB, 0x18);
        put("SLA", Form.SHIFT  , PREFIX_CB, 0x20);
        put("SRA", Form.SHIFT  , PREFIX_CB, 0x28);
        put("SRL", Form.SHIFT  , PREFIX_CB, 0x38);
        put("BIT", Form.BITOPS , PREFIX_CB, 0x40);
        put("RES", Form.BITOPS , PREFIX_CB, 0x80);
        put("SET", Form.BITOPS , PREFIX_CB, 0xC0);

        // ED-набор: безоперандные и блочные команды, режимы прерываний
        put("NEG" , Form.NONE, PREFIX_ED, 0x44);
        put("RETN", Form.NONE, PREFIX_ED, 0x45);
        put("RETI", Form.NONE, PREFIX_ED, 0x4D);
        put("RRD" , Form.NONE, PREFIX_ED, 0x67);
        put("RLD" , Form.NONE, PREFIX_ED, 0x6F);
        put("IM"  , Form.IM  , PREFIX_ED, 0x46);
        put("LDI" , Form.NONE, PREFIX_ED, 0xA0);
        put("CPI" , Form.NONE, PREFIX_ED, 0xA1);
        put("INI" , Form.NONE, PREFIX_ED, 0xA2);
        put("OUTI", Form.NONE, PREFIX_ED, 0xA3);
        put("LDD" , Form.NONE, PREFIX_ED, 0xA8);
        put("CPD" , Form.NONE, PREFIX_ED, 0xA9);
        put("IND" , Form.NONE, PREFIX_ED, 0xAA);
        put("OUTD", Form.NONE, PREFIX_ED, 0xAB);
        put("LDIR", Form.NONE, PREFIX_ED, 0xB0);
        put("CPIR", Form.NONE, PREFIX_ED, 0xB1);
        put("INIR", Form.NONE, PREFIX_ED, 0xB2);
        put("OTIR", Form.NONE, PREFIX_ED, 0xB3);
        put("LDDR", Form.NONE, PREFIX_ED, 0xB8);
        put("CPDR", Form.NONE, PREFIX_ED, 0xB9);
        put("INDR", Form.NONE, PREFIX_ED, 0xBA);
        put("OTDR", Form.NONE, PREFIX_ED, 0xBB);

        RESERVED_WORDS.addAll(
                Arrays.asList(("A B C D E H L F I R BC DE HL SP AF IX IY IXH IXL IYH IYL NZ Z NC PO PE P M")
                        .split(" ")));
    }

    private AsmZ80OpTable() {
        throw new IllegalStateException("util class");
    }

    private static void put(final String mnemonic, final Form form, final int prefix, final int base) {
        TABLE.put(mnemonic, new Op(form, prefix, base));
        RESERVED_WORDS.add(mnemonic);
    }

    /**
     * Ищет команду по мнемонике без учёта регистра.
     *
     * @param mnemonic мнемоника в исходной записи
     * @return запись таблицы или null, если мнемоника неизвестна
     */
    @Nullable
    static Op get(final @Nullable String mnemonic) {
        return (mnemonic == null) || mnemonic.isEmpty() ? null : TABLE.get(mnemonic.toUpperCase(Locale.ROOT));
    }

    /**
     * Проверяет, является ли слово мнемоникой, директивой или именем
     * регистра/условия Z80. Используется для распознавания меток без двоеточия:
     * {@code B:} или {@code SP:} собирали бы неоднозначный исходник.
     *
     * @param word проверяемое слово
     * @return true = слово занято командой/директивой/регистром, меткой быть не может
     */
    static boolean isReservedWord(final @Nullable String word) {
        final String upper = (word == null) ? "" : word.toUpperCase(Locale.ROOT);
        return !upper.isEmpty() && (TABLE.containsKey(upper) || RESERVED_WORDS.contains(upper));
    }

    /** Формы операндов команд Z80. */
    enum Form {
        /** Без операндов: NOP, DAA, ..., ED-команды (NEG, LDIR, ...). */
        NONE,
        /** ADD/ADC/SUB/SBC/AND/XOR/OR/CP: A,r | r | (HL) | n | (IX+d) | (IY+d); для ADD/ADC/SBC ещё и 16-битные пары. */
        ALU8,
        /** INC/DEC: 8-битный регистр, (HL), (IX+d)/(IY+d) или пара с индексными. */
        INC_DEC,
        /** Семейство LD (вся раскладка — в {@link AsmZ80#doLd}). */
        LD,
        /** PUSH/POP: BC,DE,HL,AF и IX,IY. */
        PUSH_POP,
        /** EX DE,HL / EX AF,AF' / EX (SP),HL|IX|IY. */
        EX,
        /** RET без операндов или RET cc. */
        RET_CC,
        /** JP nn | JP cc,nn | JP (HL) | JP (IX) | JP (IY). */
        JP,
        /** JR цель | JR cc,цель | DJNZ цель (цель - абсолютный адрес, как печатает дизассемблер). */
        REL,
        /** CALL nn | CALL cc,nn. */
        CALL,
        /** RST n (n = 0..7). */
        RST,
        /** IN A,(n) | OUT (n),A | IN r,(C) | OUT (C),r. */
        PORT,
        /** CB-сдвиги RLC/RRC/RL/RR/SLA/SRA/SRL над r/(HL)/(IX+d)/(IY+d). */
        SHIFT,
        /** BIT/RES/SET b,r | b,(HL) | b,(IX+d) | b,(IY+d). */
        BITOPS,
        /** IM 0/1/2. */
        IM
    }

    /**
     * Запись таблицы: форма операндов, префикс и базовый байт кода.
     */
    record Op(Form fForm, int fPrefix, int fBase) {
    }
}
