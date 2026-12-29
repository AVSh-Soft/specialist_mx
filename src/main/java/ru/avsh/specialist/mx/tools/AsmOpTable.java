package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Таблица кодирования команд процессора Intel 8080A (КР580ВМ80А).
 *
 * <p>Каждая запись связывает мнемонику с формой операндов и базовым байтом кода.
 * Поиск ведётся по имени в верхнем регистре: мнемоники не зависят от регистра
 * исходника. Недокументированные коды i8080 (CB, D9, DD, ED, FD, NOP 08h..38h)
 * ассемблером не кодируются — при необходимости задавайте их через {@code DB}.</p>
 *
 * @author AVSh
 */
public final class AsmOpTable {
    /**
     * Имена регистров и пар i8080: ключи разбора операндов в {@link Asm8080}.
     * Общий дом с таблицей команд исключает расхождение написания.
     */
    static final String REG_B   = "B"  ;
    static final String REG_C   = "C"  ;
    static final String REG_D   = "D"  ;
    static final String REG_E   = "E"  ;
    static final String REG_H   = "H"  ;
    static final String REG_L   = "L"  ;
    static final String REG_M   = "M"  ;
    static final String REG_A   = "A"  ;
    static final String REG_SP  = "SP" ;
    static final String REG_PSW = "PSW";

    private static final     String[]    CONDS = {"NZ", "Z", "NC", "C", "PO", "PE", "P", "M"};
    private static final Map<String, Op> TABLE = new HashMap<>();

    static {
        put("NOP" , Form.NONE, 0x00);
        put("RLC" , Form.NONE, 0x07);
        put("RRC" , Form.NONE, 0x0F);
        put("RAL" , Form.NONE, 0x17);
        put("RAR" , Form.NONE, 0x1F);
        put("DAA" , Form.NONE, 0x27);
        put("CMA" , Form.NONE, 0x2F);
        put("STC" , Form.NONE, 0x37);
        put("CMC" , Form.NONE, 0x3F);
        put("HLT" , Form.NONE, 0x76);
        put("DI"  , Form.NONE, 0xF3);
        put("EI"  , Form.NONE, 0xFB);
        put("XCHG", Form.NONE, 0xEB);
        put("XTHL", Form.NONE, 0xE3);
        put("SPHL", Form.NONE, 0xF9);
        put("PCHL", Form.NONE, 0xE9);

        // АЛУ с регистром и АЛУ с непосредственным операндом
        final String[] alu  = {"ADD", "ADC", "SUB", "SBB", "ANA", "XRA", "ORA", "CMP"};
        final String[] aluI = {"ADI", "ACI", "SUI", "SBI", "ANI", "XRI", "ORI", "CPI"};
        final int[]    aluR = {0x80, 0x88, 0x90, 0x98, 0xA0, 0xA8, 0xB0, 0xB8};
        final int[]    imm  = {0xC6, 0xCE, 0xD6, 0xDE, 0xE6, 0xEE, 0xF6, 0xFE};
        for (int i = 0; i < alu.length; i++) {
            put( alu[i], Form.ALU_R, aluR[i]);
            put(aluI[i], Form.ALU_I,  imm[i]);
        }

        put("MOV" , Form.MOV    , 0x40);
        put("MVI" , Form.MVI    , 0x06);
        put("LXI" , Form.LXI    , 0x01);
        put("STAX", Form.RP_BD  , 0x02);
        put("LDAX", Form.RP_BD  , 0x0A);
        put("INX" , Form.RP16   , 0x03);
        put("DCX" , Form.RP16   , 0x0B);
        put("DAD" , Form.RP16   , 0x09);
        put("INR" , Form.INC_DEC, 0x04);
        put("DCR" , Form.INC_DEC, 0x05);
        put("PUSH", Form.RP2    , 0xC5);
        put("POP" , Form.RP2    , 0xC1);

        // Переходы, вызовы и возвраты по условиям
        for (int cc = 0; cc < CONDS.length; cc++) {
            put('J' + CONDS[cc], Form.ADDR  , 0xC2 | cc << 3);
            put('C' + CONDS[cc], Form.ADDR  , 0xC4 | cc << 3);
            put('R' + CONDS[cc], Form.RET_CC, 0xC0 | cc << 3);
        }

        put("JMP" , Form.ADDR, 0xC3);
        put("CALL", Form.ADDR, 0xCD);
        put("RET" , Form.NONE, 0xC9);
        put("RST" , Form.RST , 0xC7);
        put("IN"  , Form.PORT, 0xDB);
        put("OUT" , Form.PORT, 0xD3);
        put("STA" , Form.ADDR, 0x32);
        put("LDA" , Form.ADDR, 0x3A);
        put("SHLD", Form.ADDR, 0x22);
        put("LHLD", Form.ADDR, 0x2A);
    }

    private AsmOpTable() {
        throw new IllegalStateException("util class");
    }

    private static void put(final String mnemonic, final Form form, final int base) {
        TABLE.put(mnemonic, new Op(form, base));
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
     * Проверяет, является ли слово мнемоникой или директивой ассемблера.
     * Используется для распознавания меток без двоеточия.
     *
     * @param word проверяемое слово
     * @return true = слово занято командой/директивой, меткой быть не может
     */
    static boolean isReservedWord(final @Nullable String word) {
        return (word != null) && !word.isEmpty() && TABLE.containsKey(word.toUpperCase(Locale.ROOT));
    }

    /** Формы операндов команд процессора i8080. */
    enum Form {
        /** Без операндов: NOP, RLC, ..., HLT, EI, DI, XCHG, XTHL, SPHL, PCHL. */
        NONE,
        /** АЛУ с регистром: ADD/ADC/SUB/SBB/ANA/XRA/ORA/CMP r — base | r. */
        ALU_R,
        /** АЛУ с непосредственным байтом: ADI/ACI/SUI/SBI/ANI/XRI/ORI/CPI n. */
        ALU_I,
        /** MOV d,s — 0x40 | d&lt;&lt;3 | s. */
        MOV,
        /** MVI r,n — 0x06 | r&lt;&lt;3, imm8. */
        MVI,
        /** LXI rp,d16 — 0x01 | rp&lt;&lt;4, lo, hi. */
        LXI,
        /** STAX/LDAX rp(B,D) — base | rp&lt;&lt;4. */
        RP_BD,
        /** INX/DCX/DAD rp(B,D,H,SP) — base | rp&lt;&lt;4. */
        RP16,
        /** PUSH/POP rp(B,D,H,PSW) — base | rp&lt;&lt;4. */
        RP2,
        /** INR/DCR r(M допустим) — 0x04/0x05 | r&lt;&lt;3. */
        INC_DEC,
        /** Трёхбайтовая команда с адресом: JMP/CALL/Jcc/Ccc/STA/LDA/SHLD/LHLD. */
        ADDR,
        /** Условный возврат: RNZ..RM — 0xC0 | cc&lt;&lt;3. */
        RET_CC,
        /** RST n (n = 0..7) — 0xC7 | n&lt;&lt;3. */
        RST,
        /** Ввод-вывод: IN/OUT n — base, imm8. */
        PORT
    }

    /**
     * Запись таблицы: форма операндов и базовый байт кода.
     */
    record Op(Form fForm, int fBase) {
    }
}
