package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static ru.avsh.specialist.mx.tools.AsmLexer.*;
import static ru.avsh.specialist.mx.tools.AsmZ80OpTable.*;

/**
 * Двухпроходный кросс-ассемблер процессора Zilog Z80 (NMOS) на базе {@link AbstractAsm}.
 * Поддерживает полный набор документированных инструкций Z80 (включая префиксы {@code CB}, {@code ED},
 * индексные регистры {@code IX}/{@code IY} и теневой аккумулятор {@code AF'}), синтаксис CP/M
 * с символами {@code $}, {@code ?}, {@code @} в метках, директивы {@code ORG}, {@code EQU},
 * {@code DS}, {@code DB}, {@code DW}, строгую проверку кодировок через {@link AsmLexer}
 * и общий с {@link Asm8080} макро-диалект: {@code macro/endm} с подстановкой аргументов,
 * {@code local}, условную сборку {@code if/else/endif}, блок повтора {@code rept},
 * директиву {@code error} и операторы сравнения {@code eq/ne/lt/le/gt/ge}.
 *
 * @see AbstractAsm
 * @see AsmMacro
 * @see AsmZ80OpTable
 * @see AsmResult
 *
 * @author AVSh
 */
public final class AsmZ80 extends AbstractAsm {
    /** Кодировка исходников по умолчанию (KOI8-R). */
    public static final Charset KOI8_R = DEFAULT_CHARSET;

    // Виды разобранных операндов
    /** 8-битный регистр: слот кодировки B=0..L=5, A=7. */
    private static final int OPD_REG8  = 0;
    /** 16-битная пара: BC=0, DE=1, HL=2, SP=3, IX=4, IY=5, AF=6, AF'=7. */
    private static final int OPD_REG16 = 1;
    /** Условие: NZ=0, Z=1, NC=2, PO=4, PE=5, P=6, M=7. */
    private static final int OPD_COND  = 2;
    /** Непосредственное значение/метка: байт, слово, адрес, номер бита, цель перехода. */
    private static final int OPD_IMM   = 3;
    /** Косвенная ячейка: (BC)=0, (DE)=1, (HL)=2, (C)=3, (SP)=4, (nn)=5, (IX+d)=6, (IY+d)=7. */
    private static final int OPD_MEM   = 4;
    /** Регистр прерываний I и счётчик обновления R. */
    private static final int OPD_REG_I = 5;
    private static final int OPD_REG_R = 6;
    /** Буква C — и регистр (слот 1), и условие C (номер 3): контекст решает. */
    private static final int OPD_C     = 7;

    // Слоты пар и ячеек — два независимых пространства: одна цифра значит разное
    // (isReg16(6) — это AF, а isMem(6) — это (IX+d)).
    /** Слоты пар в операнде-регистре (OPD_REG16): BC, DE, HL, SP — порядок кодирования команд; IX/IY идут под префиксом DD/FD, AF — только стек, AF' — только EX. */
    private static final int RP_BC       = 0;
    private static final int RP_DE       = 1;
    private static final int RP_HL       = 2;
    private static final int RP_SP       = 3;
    private static final int RP_IX       = 4;
    private static final int RP_IY       = 5;
    private static final int RP_AF       = 6;
    /** Теневая пара AF' (EX AF,AF'). */
    private static final int RP_AF_SHADOW = 7;

    /** Слоты косвенных ячеек (OPD_MEM): (BC), (DE), (HL), (C), (SP), (nn), (IX+d), (IY+d). */
    private static final int IM_BC = 0;
    private static final int IM_DE = 1;
    private static final int IM_HL = 2;
    private static final int IM_C  = 3;
    private static final int IM_SP = 4;
    private static final int IM_NN = 5;
    private static final int IM_IX = 6;
    private static final int IM_IY = 7;

    /** Слот аккумулятора A в восьмибитных операндах (остальные: B=0, C=1, D=2, E=3, H=4, L=5, (HL)=6). */
    private static final int RG_A = 7;

    private AsmZ80(final @NotNull Charset cs, final @NotNull List<SourceLine> lines) {
        super(cs, lines);
    }

    /** Транслирует текст программы Z80 в бинарный образ и листинг ({@link AsmResult}). */
    @NotNull
    public static AsmResult assemble(final @NotNull String text, final @NotNull Charset cs) {
        final String src = text.startsWith("\uFEFF") ? text.substring(1) : text;
        final var parsed = AsmMacro.expand(
                parseLines(src, true, AsmZ80OpTable::isReservedWord), true, AsmZ80OpTable::isReservedWord);
        return new AsmZ80(cs, parsed).compile();
    }

    /** Запускает ассемблер Z80 из командной строки ({@code источник [--enc имя] [-o файл] [--lst файл]}). */
    static void main(final @NotNull String[] args) {
        executeCli("AsmZ80", args, AsmZ80::assemble);
    }

    /** Записывает команду из префикса и кода (без операндов). */
    private static void addCode(final @NotNull Op op, final @NotNull List<Integer> bytes) {
        if (op.fPrefix() != 0) {
            bytes.add(op.fPrefix());
        }
        bytes.add(op.fBase());
    }

    /** Пара в первом операнде: только HL/IX/IY участвуют в 16-битных ADD/ADC/SBC. */
    private static boolean isPairOperand(final @Nullable Operand opd) {
        return (opd != null) && (opd.fKind == OPD_REG16)
                && ((opd.fReg == RP_HL) || (opd.fReg == RP_IX) || (opd.fReg == RP_IY));
    }

    /** Индексная пара IX/IY в операнде-регистре (слоты RP_IX/RP_IY). */
    private static boolean isIndexPair(final @Nullable Operand opd) {
        return (opd != null) && (opd.fKind == OPD_REG16)
                && ((opd.fReg == RP_IX) || (opd.fReg == RP_IY));
    }

    /** Индексная ячейка (IX+d)/(IY+d) (слоты IM_IX/IM_IY). */
    private static boolean isIndexMem(final @Nullable Operand opd) {
        return (opd != null) && (opd.fKind == OPD_MEM)
                && ((opd.fReg == IM_IX) || (opd.fReg == IM_IY));
    }

    /** Префикс DD/FD ячейки (IX+d)/(IY+d): слоты IM_IX и IM_IY. */
    private static int prefixOfCell(final @NotNull Operand opd) {
        return (opd.fReg == IM_IX) ? 0xDD : 0xFD;
    }

    /** Префикс DD/FD индексной пары IX/IY: слоты RP_IX и RP_IY. */
    private static int prefixOfPair(final @NotNull Operand opd) {
        return (opd.fReg == RP_IX) ? 0xDD : 0xFD;
    }

    @Override
    protected boolean targetsZ80() {
        return true;
    }

    @Override
    void emitInstruction(@NotNull SourceLine line) {
        final Op op = get(line.instruction);
        if (op == null) {
            throw new AsmError(line.lineNumber, "неизвестная команда '" + line.instruction + "'");
        }
        final List<Integer> bytes = new ArrayList<>();
        switch (op.fForm()) {
            case NONE     -> {
                checkOperandCount(line, 0);
                addCode(  op, bytes);
            }
            case ALU8     ->   doAlu8(  op, line, bytes);
            case INC_DEC  -> doIncDec(  op, line, bytes);
            case LD       ->     doLd(line, bytes);
            case PUSH_POP ->     doPm(  op, line, bytes);
            case EX       ->     doEx(line, bytes);
            case RET_CC   ->  doRetCc(line, bytes);
            case JP       ->     doJp(line, bytes);
            case REL      ->    doRel(line, bytes);
            case CALL     ->   doCall(line, bytes);
            case RST      ->    doRst(line, bytes);
            case PORT     ->   doPort(line, bytes);
            case SHIFT    ->  doShift(  op, line, bytes);
            case BITOPS   -> doBitOps(  op, line, bytes);
            case IM       ->     doIm(line, bytes);
            default -> throw new AsmError(line.lineNumber, "неподдержанная форма команды " + line.instruction);
        }
        emitBytes(line, bytes);
    }

    /** Разбирает косвенный операнд {@code (nn)}, {@code (rp)}, {@code (IX+d)} или арифметическое выражение со скобками. */
    @NotNull
    private Operand indirect(final @NotNull String token, final @NotNull SourceLine line) {
        int depth  =  0;
        int close  = -1;
        char quote =  0;
        int i = 0;
        while (i < token.length()) {
            final char ch = token.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    if ((i + 1 < token.length()) && (token.charAt(i + 1) == quote)) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                i++;
            } else if ((ch == '\'') || (ch == '\"')) {
                quote = ch;
                i++;
            } else if (ch == '(') {
                depth++;
                i++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    close = i;
                    break;
                }
                i++;
            } else {
                i++;
            }
        }
        if (close < 0) {
            throw new AsmError(line.lineNumber, "нет ')' в '" + token + "'");
        }
        if (close != token.length() - 1) {
            return new Operand(OPD_IMM, 0, token, token);
        }
        final String inner = token.substring(1, close).trim();
        int nameEnd = 0;
        while ((nameEnd < inner.length())
                && (isIdentChar(inner.charAt(nameEnd)) || (inner.charAt(nameEnd) == '\''))) {
            nameEnd++;
        }
        final String name = inner.substring(0, nameEnd).toUpperCase(Locale.ROOT);
        return switch (name) {
            case REG_BC -> new Operand(OPD_MEM, 0, null, token);
            case REG_DE -> new Operand(OPD_MEM, 1, null, token);
            case REG_HL -> new Operand(OPD_MEM, 2, null, token);
            case REG_C  -> new Operand(OPD_MEM, 3, null, token);
            case REG_SP -> new Operand(OPD_MEM, 4, null, token);
            case REG_IX, REG_IY -> {
                final String rest = inner.substring(nameEnd).trim();
                final int slot = REG_IX.equals(name) ? 6 : 7;
                if (rest.isEmpty()) {
                    yield new Operand(OPD_MEM, slot, null, token);
                }
                final char sign = rest.charAt(0);
                if ((sign != '+') && (sign != '-')) {
                    throw new AsmError(line.lineNumber, "некосвенная ячейка '" + token + "'");
                }
                yield new Operand(OPD_MEM, slot, rest, token);
            }
            default -> new Operand(OPD_MEM, 5, inner, token);
        };
    }

    /**
     * АЛУ с 8-битным операндом и (для ADD/ADC/SBC) с парой: первый операнд A
     * опционален (так печатает дизассемблер для SUB/AND/XOR/OR/CP и допускает
     * полный синтаксис документации для ADD A,B), пара ведёт в 16-битную ветку.
     */
    private void doAlu8(final @NotNull Op op,
                        final @NotNull SourceLine line,
                        final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(line);
        if (ops.length == 2) {
            if (isPairOperand(ops[0])) {
                doAlu16(line, ops[0], ops[1], bytes);
                return;
            }
            if (!ops[0].isReg8(RG_A)) {
                throw new AsmError(line.lineNumber, line.instruction
                        + ": ожидался аккумулятор A, есть '" + ops[0].fText + "'");
            }
            emitAlu8(op, line, ops[1], bytes);
            return;
        }
        if (ops.length != 1) {
            throw new AsmError(line.lineNumber, line.instruction + ": ждал 1..2 операндов, есть " + ops.length);
        }
        if (isPairOperand(ops[0])) {
            // ADD HL без второго операнда бессмысленна; даем стандартное сообщение
            throw new AsmError(line.lineNumber, line.instruction + ": ждал 2 операндов, есть 1");
        }
        emitAlu8(op, line, ops[0], bytes);
    }

    /** INC/DEC над регистром, (HL)/(IX+d)/(IY+d) или парой (включая IX/IY). */
    private void doIncDec(final @NotNull Op op  ,
                          final @NotNull SourceLine line,
                          final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(line);
        if (ops.length != 1) {
            throw new AsmError(line.lineNumber, line.instruction + ": ждал 1 операнда, есть " + ops.length);
        }
        final boolean inc = "INC".equals(line.upperInstruction());
        final Operand opd = ops[0];
        switch (opd.fKind) {
            case OPD_REG8, OPD_C -> {
                if (line.instruction != null) {
                    bytes.add((inc ? 0x04 : 0x05) | wantReg8(opd, line, line.instruction) << 3);
                }
                return;
            }
            case OPD_MEM -> {
                if (opd.isMem(IM_HL)) { // (HL)
                    bytes.add(inc ? 0x34 : 0x35);
                    return;
                }
                if (isIndexMem(opd)) {
                    bytes.add(prefixOfCell(opd));
                    bytes.add(inc ? 0x34 : 0x35);
                    bytes.add(displacement(opd, line) & 0xFF);
                    return;
                }
            }
            case OPD_REG16 -> {
                if (opd.fReg <= RP_SP) {
                    bytes.add((inc ? 0x03 : 0x0B) | opd.fReg << 4);
                    return;
                }
                if (isIndexPair(opd)) {
                    bytes.add(prefixOfPair(opd));
                    bytes.add(inc ? 0x23 : 0x2B);
                    return;
                }
            }
            default -> {
                //
            }
        }
        throw new AsmError(line.lineNumber, line.instruction + ": операнд не подходит '" + opd.fText + "'");
    }

    /**
     * Семейство LD: восьмибитные передачи (включая (HL)/(IX+d)/(IY+d)),
     * 16-битные пары, память (nn), SP и регистры I/R.
     */
    private void doLd(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        checkOperandCount(line, 2);
        final Operand dst = operand(line.operands.get(0), line);
        final Operand src = operand(line.operands.get(1), line);

        switch (dst.fKind) {
            case OPD_REG8, OPD_C -> {
                final int slot = wantReg8(dst, line, MN_LD);
                switch (src.fKind) {
                    case OPD_REG8, OPD_C -> {
                        bytes.add(0x40 | slot << 3 | wantReg8(src, line, MN_LD));
                        return;
                    }
                    case OPD_REG_I, OPD_REG_R -> {
                        // LD A,I / LD A,R — приемник обязан быть аккумулятором
                        if (slot == RG_A) {
                            bytes.add(0xED);
                            bytes.add((src.fKind == OPD_REG_I) ? 0x57 : 0x5F);
                            return;
                        }
                    }
                    case OPD_MEM -> {
                        switch (src.fReg) {
                            case IM_HL -> {
                                bytes.add(0x40 | slot << 3 | 6);
                                return;
                            }
                            case IM_IX, IM_IY -> {
                                bytes.add(prefixOfCell(src));
                                bytes.add(0x40 | slot << 3 | 6);
                                bytes.add(displacement(src, line) & 0xFF);
                                return;
                            }
                            case IM_BC, IM_DE, IM_NN -> {
                                if (slot == RG_A) {
                                    if (src.fReg == IM_BC) {
                                        bytes.add(0x0A);
                                        return;
                                    }
                                    if (src.fReg == IM_DE) {
                                        bytes.add(0x1A);
                                        return;
                                    }
                                    bytes.add(0x3A);
                                    addWord(bytes, memAddress(src, line));
                                    return;
                                }
                            }
                            default -> {
                                //
                            }
                        }
                    }
                    case OPD_IMM -> {
                        bytes.add(0x06 | slot << 3);
                        if (src.fExpr != null) {
                            bytes.add(evalByte(src.fExpr, line.lineNumber));
                        }
                        return;
                    }
                    default -> {
                        //
                    }
                }
            }
            case OPD_REG_I, OPD_REG_R -> {
                // LD I,A / LD R,A — источник обязан быть аккумулятором
                if (src.isReg8(RG_A)) {
                    bytes.add(0xED);
                    bytes.add((dst.fKind == OPD_REG_I) ? 0x47 : 0x4F);
                    return;
                }
            }
            case OPD_REG16 -> {
                switch (dst.fReg) {
                    case RP_BC, RP_DE, RP_HL, RP_SP -> {
                        switch (src.fKind) {
                            case OPD_IMM:
                                bytes.add(0x01 | dst.fReg << 4);
                                if (src.fExpr != null) {
                                    addWord(bytes, evalWord(src.fExpr, line.lineNumber));
                                }
                                return;

                            case OPD_MEM:
                                if (src.isMem(IM_NN)) { //    rp,(nn)
                                    if (dst.fReg == RP_HL) { // LD HL,(nn)
                                        bytes.add(0x2A);
                                    } else {
                                        bytes.add(0xED);
                                        bytes.add(0x4B | dst.fReg << 4);
                                    }
                                    addWord(bytes, memAddress(src, line));
                                    return;
                                }
                                break;

                            case OPD_REG16:
                                if ((dst.fReg == RP_SP) && (src.fReg == RP_HL)) { // LD SP,HL
                                    bytes.add(0xF9);
                                    return;
                                }
                                if ((dst.fReg == RP_SP) && isIndexPair(src)) { // LD SP,IX/IY
                                    bytes.add(prefixOfPair(src));
                                    bytes.add(0xF9);
                                    return;
                                }
                                break;

                            default:
                                break;
                        }
                    }
                    case RP_IX, RP_IY -> {
                        final int prefix = prefixOfPair(dst);
                        switch (src.fKind) {
                            case OPD_IMM -> {
                                bytes.add(prefix);
                                bytes.add(  0x21);
                                if (src.fExpr != null) {
                                    addWord(bytes, evalWord(src.fExpr, line.lineNumber));
                                }
                                return;
                            }
                            case OPD_MEM -> {
                                if (src.isMem(IM_NN)) { // IX,(nn)
                                    bytes.add(prefix);
                                    bytes.add(0x2A);
                                    addWord(bytes, memAddress(src, line));
                                    return;
                                }
                            }
                            default -> {
                                //
                            }
                        }
                    }
                    default -> { // AF/AF' — не нагрузка LD
                    }
                }
            }
            case OPD_MEM -> {
                switch (dst.fReg) {
                    case IM_IX, IM_IY -> { // (IX+d)/(IY+d)
                        final int prefix = prefixOfCell(dst);
                        switch (src.fKind) {
                            case OPD_REG8, OPD_C -> {
                                bytes.add(prefix);
                                bytes.add(0x70 | wantReg8(src, line, MN_LD));
                                bytes.add(displacement(dst, line) & 0xFF);
                                return;
                            }
                            case OPD_IMM -> {
                                bytes.add(prefix);
                                bytes.add(0x36);
                                bytes.add(displacement(dst, line) & 0xFF);
                                if (src.fExpr != null) {
                                    bytes.add(evalByte(src.fExpr, line.lineNumber));
                                }
                                return;
                            }
                            default -> {
                                //
                            }
                        }
                    }
                    case IM_BC -> {
                        if (src.isReg8(RG_A)) {
                            bytes.add(0x02);
                            return;
                        }
                    }
                    case IM_DE -> {
                        if (src.isReg8(RG_A)) {
                            bytes.add(0x12);
                            return;
                        }
                    }
                    case IM_HL -> {
                        switch (src.fKind) {
                            case OPD_REG8, OPD_C -> {
                                bytes.add(0x70 | wantReg8(src, line, MN_LD));
                                return;
                            }
                            case OPD_IMM -> {
                                bytes.add(0x36);
                                if (src.fExpr != null) {
                                    bytes.add(evalByte(src.fExpr, line.lineNumber));
                                }
                                return;
                            }
                            default -> {
                                //
                            }
                        }
                    }
                    case IM_NN -> { // (nn),...
                        final int addr = memAddress(dst, line);
                        if (src.isReg8(RG_A)) { // (nn),A
                            bytes.add(0x32);
                            addWord(bytes, addr);
                            return;
                        }
                        if (src.isReg16(RP_HL)) { // (nn),HL
                            bytes.add(0x22);
                            addWord(bytes, addr);
                            return;
                        }
                        if (isIndexPair(src)) { // (nn),IX|IY
                            bytes.add(prefixOfPair(src));
                            bytes.add(0x22);
                            addWord(bytes, addr);
                            return;
                        }
                        if ((src.isReg16(RP_BC)) || (src.isReg16(RP_DE)) || (src.isReg16(RP_SP))) {
                            bytes.add(0xED); // (nn),rp
                            bytes.add(0x43 | src.fReg << 4);
                            addWord(bytes, addr);
                            return;
                        }
                    }
                    default -> { // (C),(SP) — не нагрузка LD
                    }
                }
            }
            default -> {
                //
            }
        }
        throw new AsmError(line.lineNumber, "LD: операнд не подходит '" + dst.fText + ", " + src.fText + "'");
    }
    
    /** PUSH/POP пары BC/DE/HL/AF и индексных IX/IY. */
    private void doPm(final @NotNull Op op   ,
                      final @NotNull SourceLine line,
                      final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(line);
        if (ops.length != 1) {
            throw new AsmError(line.lineNumber, line.instruction + ": ждал 1 операнда, есть " + ops.length);
        }
        final Operand opd = ops[0];
        if (opd.isReg16(RP_AF)) { // AF — четвёртая пара стека
            bytes.add(op.fBase() | 3 << 4);
            return;
        }
        if ((opd.fKind == OPD_REG16) && (opd.fReg <= RP_SP)) {
            bytes.add(op.fBase() | opd.fReg << 4);
            return;
        }
        if (isIndexPair(opd)) { // PUSH IX / POP IY:
            bytes.add(prefixOfPair(opd)); // второй байт - форма HL той же команды
            bytes.add(op.fBase() | 2 << 4);
            return;
        }
        throw new AsmError(line.lineNumber, line.instruction + ": не пара PUSH/POP '" + opd.fText + "'");
    }

    /** EX DE,HL / EX AF,AF' / EX (SP),HL|IX|IY. */
    private void doEx(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(line);
        if (ops.length != 2) {
            throw new AsmError(line.lineNumber, line.instruction + ": ждал 2 операндов, есть " + ops.length);
        }
        final Operand a = ops[0];
        final Operand b = ops[1];
        if (a.isReg16(RP_DE) && b.isReg16(RP_HL)) { // EX DE,HL
            bytes.add(0xEB);
            return;
        }
        if (a.isReg16(RP_AF) && b.isReg16(RP_AF_SHADOW)) { // EX AF,AF'
            bytes.add(0x08);
            return;
        }
        if (a.isReg16(RP_AF_SHADOW) && b.isReg16(RP_AF)) { // обратный порядок той же пары
            bytes.add(0x08);
            return;
        }
        if (a.isMem(IM_SP)) { // EX (SP),pair
            if (b.isReg16(RP_HL)) {
                bytes.add(0xE3);
                return;
            }
            if (isIndexPair(b)) {
                bytes.add(prefixOfPair(b));
                bytes.add(0xE3);
                return;
            }
        }
        throw new AsmError(line.lineNumber, line.instruction + ": операнд не подходит '" + a.fText + ", " + b.fText + "'");
    }

    /** RET без операндов или RET cc. */
    private void doRetCc(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        if (line.operands.isEmpty()) {
            bytes.add(0xC9);
            return;
        }
        checkOperandCount(line, 1);
        bytes.add(0xC0 | wantCond(operand(line.operands.getFirst(), line), line, "RET") << 3);
    }

    /** JP nn | JP cc,nn | JP (HL)|(IX)|(IY). */
    private void doJp(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(line);
        if (ops.length == 2) {
            bytes.add(0xC2 | wantCond(ops[0], line, MN_JP) << 3);
            addWord(bytes, jumpTarget(ops[1], line));
            return;
        }
        if (ops.length != 1) {
            throw new AsmError(line.lineNumber, "JP: ждал 1..2 операндов, есть " + ops.length);
        }
        final Operand opd = ops[0];
        if (opd.fKind == OPD_IMM) {
            bytes.add(0xC3);
            addWord(bytes, jumpTarget(opd, line));
            return;
        }
        if (opd.fKind == OPD_MEM) {
            if (opd.isMem(IM_HL)) { // JP (HL)
                bytes.add(0xE9);
                return;
            }
            if (isIndexMem(opd)) { // JP (IX)/(IY) — без смещения
                if (opd.fExpr != null) {
                    throw new AsmError(line.lineNumber, "JP: не индексный регистр '" + opd.fText + "'");
                }
                bytes.add(prefixOfCell(opd));
                bytes.add(0xE9);
                return;
            }
        }
        throw new AsmError(line.lineNumber, "JP: операнд не подходит '" + opd.fText + "'");
    }

    /** JR цель | JR cc,цель | DJNZ цель; цель - абсолютный адрес, как у дизассемблера. */
    private void doRel(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(line);
        final int opcode;
        final int offset;
        if ("DJNZ".equals(line.upperInstruction())) {
            if (ops.length != 1) {
                throw new AsmError(line.lineNumber, "DJNZ: ждал 1 операнда, есть " + ops.length);
            }
            opcode = 0x10;
            offset = relativeOffset(ops[0], line);
        } else {
            if (ops.length == 1) {
                opcode = 0x18;
                offset = relativeOffset(ops[0], line);
            } else if (ops.length == 2) {
                opcode = 0x20 | wantCond(ops[0], line, MN_JR) << 3;
                offset = relativeOffset(ops[1], line);
            } else {
                throw new AsmError(line.lineNumber, "JR: ждал 1..2 операндов, есть " + ops.length);
            }
        }
        bytes.add(opcode);
        bytes.add(offset & 0xFF);
    }

    /** CALL nn | CALL cc,nn. */
    private void doCall(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(line);
        if (ops.length == 1) {
            bytes.add(0xCD);
            addWord(bytes, jumpTarget(ops[0], line));
            return;
        }
        if (ops.length == 2) {
            bytes.add(0xC4 | wantCond(ops[0], line, "CALL") << 3);
            addWord(bytes, jumpTarget(ops[1], line));
            return;
        }
        throw new AsmError(line.lineNumber, "CALL: ждал 1..2 операндов, есть " + ops.length);
    }

    /** RST n: номер 0..7 или адрес вектора, кратный 8 (так его печатает дизассемблер). */
    private void doRst(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        checkOperandCount(line, 1);
        final int value = evalExpr(noString(line.operands.getFirst(), line), line.lineNumber);
        // номер — 0..7; всё прочее обязано быть адресом из ряда 0, 8, 10h..38h
        final int n;
        if ((value >= 0) && (value <= 7)) {
            n = value;
        } else if ((value > 0) && (value <= 0x38) && ((value & 0x07) == 0)) {
            n = value >> 3;
        } else {
            throw new AsmError(line.lineNumber, "RST: номер вне 0..7: " + value);
        }
        bytes.add(0xC7 | n << 3);
    }

    /** IN A,(n) | OUT (n),A | IN r,(C) | OUT (C),r. */
    private void doPort(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        checkOperandCount(line, 2);
        final Operand a = operand(line.operands.get(0), line);
        final Operand b = operand(line.operands.get(1), line);
        if (MN_IN.equals(line.upperInstruction())) {
            if (b.isMem(IM_C)) { // IN r,(C) - любой 8-битный регистр
                bytes.add(0xED);
                bytes.add(0x40 | wantReg8(a, line, MN_IN) << 3);
                return;
            }
            if (b.isMem(IM_NN) && a.isReg8(RG_A)) { // IN A,(n) - только аккумулятор
                bytes.add(0xDB);
                bytes.add(portNumber(b, line));
                return;
            }
        } else {
            if (a.isMem(IM_C)) { // OUT (C),r
                bytes.add(0xED);
                bytes.add(0x41 | wantReg8(b, line, "OUT") << 3);
                return;
            }
            if (a.isMem(IM_NN) && b.isReg8(RG_A)) { // OUT (n),A
                bytes.add(0xD3);
                bytes.add(portNumber(a, line));
                return;
            }
        }
        throw new AsmError(line.lineNumber, line.instruction + ": операнд не подходит '"
                + a.fText + ", " + b.fText + "'");
    }

    /** CB-сдвиги RLC/RRC/RL/RR/SLA/SRA/SRL. */
    private void doShift(final @NotNull Op op,
                         final @NotNull SourceLine line,
                         final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(line);
        if (ops.length != 1) {
            throw new AsmError(line.lineNumber, line.instruction + ": ждал 1 операнда, есть " + ops.length);
        }
        emitCb(op, line, 0, false, ops[0], bytes);
    }

    /** BIT/RES/SET b,<ячейка>. */
    private void doBitOps(final @NotNull Op op,
                          final @NotNull SourceLine line,
                          final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(line);
        if (ops.length != 2) {
            throw new AsmError(line.lineNumber, line.instruction + ": ждал 2 операндов, есть " + ops.length);
        }
        final Operand bitOpd = ops[0];
        if (bitOpd.fKind != OPD_IMM) {
            throw new AsmError(line.lineNumber, line.instruction + ": ждал номер бита, есть '" + bitOpd.fText + "'");
        }
        final int bit = evalExpr(noString(bitOpd.fExpr, line), line.lineNumber);
        if (strictMode && !unresolvedRef && ((bit < 0) || (bit > 7))) {
            throw new AsmError(line.lineNumber, "бит вне 0..7: " + bit);
        }
        emitCb(op, line, bit, true, ops[1], bytes);
    }

    /** IM 0/1/2. */
    private void doIm(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        checkOperandCount(line, 1);
        final int mode = evalExpr(noString(line.operands.getFirst(), line), line.lineNumber);
        if ((mode < 0) || (mode > 2)) {
            throw new AsmError(line.lineNumber, "IM: режим вне 0..2: " + mode);
        }
        bytes.add(0xED);
        bytes.add((mode == 0) ? 0x46 : ((mode == 1) ? 0x56 : 0x5E));
    }

    /** 8-битная АЛУ-форма: слот регистра, (HL), (IX+d)/(IY+d) или непосредственный байт. */
    private void emitAlu8(final @NotNull Op op  ,
                          final @NotNull SourceLine line,
                          final @Nullable Operand opd,
                          final @NotNull  List<Integer> bytes) {

        if (opd == null) {
            throw new AsmError(line.lineNumber, line.instruction + ": нет операнда");
        }
        switch (opd.fKind) {
            case OPD_REG8 -> {
                bytes.add(op.fBase() | opd.fReg);
                return;
            }
            case OPD_C -> {
                bytes.add(op.fBase() | 1);
                return;
            }
            case OPD_MEM -> {
                if (opd.isMem(IM_HL)) { // (HL)
                    bytes.add(op.fBase() | 6);
                    return;
                }
                if (isIndexMem(opd)) {
                    bytes.add(prefixOfCell(opd));
                    bytes.add(op.fBase() | 6);
                    bytes.add(displacement(opd, line) & 0xFF);
                    return;
                }
            }
            case OPD_IMM -> {
                // Непосредственные формы сидят на 46h выше r-форм: 80h -> C6h.
                // Символьные литералы в иммедиате законны ('A' = код байта).
                bytes.add(op.fBase() + 0x46);
                if (opd.fExpr != null) {
                    bytes.add(evalByte(opd.fExpr, line.lineNumber));
                }
                return;
            }
            default -> {
                //
            }
        }
        throw new AsmError(line.lineNumber, line.instruction + ": операнд не подходит '" + opd.fText + "'");
    }

    /** 16-битные ADD HL,rp / ADD IX|IY,pp / ADC HL,ss / SBC HL,ss. */
    private void doAlu16(final @NotNull SourceLine line,
                         final @NotNull Operand dst,
                         final @NotNull Operand src,
                         final @NotNull List<Integer> bytes) {

        final String mnemonic = line.upperInstruction();
        if ("ADD".equals(mnemonic)) {
            if (dst.fReg == RP_HL) { // ADD HL,rp
                bytes.add(0x09 | rpSlot(src, line, "ADD") << 4);
                return;
            }
            if (isIndexPair(dst)) { // ADD IX/IY,pp
                bytes.add(prefixOfPair(dst));
                bytes.add(0x09 | indexRpSlot(src, line, "ADD") << 4);
                return;
            }
            throw new AsmError(line.lineNumber, "ADD: не регистровая пара '" + dst.fText + "'");
        }
        if ("ADC".equals(mnemonic) || "SBC".equals(mnemonic)) {
            if (dst.fReg != RP_HL) {
                throw new AsmError(line.lineNumber, line.instruction + ": не пара HL '" + dst.fText + "'");
            }
            bytes.add(0xED);
            // ADC HL,ss = ED 4A|ss<<4; SBC HL,ss = ED 42|ss<<4
            bytes.add(("ADC".equals(mnemonic) ? 0x4A : 0x42) | rpSlot(src, line, mnemonic) << 4);
            return;
        }
        throw new AsmError(line.lineNumber, mnemonic + ": не регистровая пара '" + dst.fText + "'");
    }

    /** Слот пары 0..3 (BC,DE,HL,SP). */
    private int rpSlot(final @Nullable Operand opd, final @NotNull SourceLine line, final @NotNull String what) {
        if ((opd != null) && (opd.fKind == OPD_REG16) && (opd.fReg <= RP_SP)) {
            return opd.fReg;
        }
        throw new AsmError(line.lineNumber, what + ": не регистровая пара '"
                + ((opd == null) ? "" : opd.fText) + "'");
    }

    /** Слот индексной пары для ADD IX/IY: BC=0, DE=1, свой индексный=2, SP=3. */
    private int indexRpSlot(final @Nullable Operand opd, final @NotNull SourceLine line, final @NotNull String what) {
        if ((opd != null) && (opd.fKind == OPD_REG16)) {
            switch (opd.fReg) {
                case RP_BC, RP_DE -> {
                    return opd.fReg;
                }
                case RP_IX, RP_IY -> {
                    return RP_HL;
                }
                case RP_SP -> {
                    return RP_SP;
                }
                default -> {
                    //
                }
            }
        }
        throw new AsmError(line.lineNumber, what + ": не индексный регистр '" + ((opd == null) ? "" : opd.fText) + "'");
    }

    /** Смещение относительного перехода: цель печатается абсолютным адресом. */
    private int relativeOffset(final @Nullable Operand opd, final @NotNull SourceLine line) {
        if ((opd == null) || (opd.fKind != OPD_IMM)) {
            throw new AsmError(line.lineNumber, line.instruction + ": операнд не подходит '"
                    + ((opd == null) ? "" : opd.fText) + "'");
        }
        final int target = evalAddress(noString(opd.fExpr, line), line.lineNumber);
        // Смещение считается от конца команды, как у процессора
        final int offset = target - (curAddr + 2);
        // Диапазон контролируется только когда значения уже сошлись:
        // промежуточные раунды подставляют нули и дали бы ложную тревогу.
        if (strictMode && !unresolvedRef && ((offset < -128) || (offset > 127))) {
            throw new AsmError(line.lineNumber, "переход за пределы диапазона -128..127: цель "
                    + hex16(target) + " из " + hex16(curAddr));
        }
        return offset;
    }

    /** Номер порта: строгий байт (-128..255), строки запрещены. */
    private int portNumber(final @NotNull Operand opd, final @NotNull SourceLine line) {
        return evalByte(noString(opd.fExpr, line), line.lineNumber);
    }

    /**
     * Кодирует CB-команду: код = база | бит&lt;&lt;3 | слот. Слот 6 кодирует
     * (HL), а с префиксом DD/FD — ячейку (IX+d)/(IY+d) со своим смещением.
     */
    private void emitCb(final @NotNull Op op ,
                        final @NotNull SourceLine line,
                        final int      bit   ,
                        final boolean  hasBit,
                        final @NotNull Operand cell,
                        final @NotNull List<Integer> bytes) {

        int slot = 6;
        if (!cell.isMem(IM_HL) && !isIndexMem(cell) && (line.instruction != null)) {
            slot = wantReg8(cell, line, line.instruction);
        }

        final int code = op.fBase() | (hasBit ? bit << 3 : 0) | slot;
        if (isIndexMem(cell)) {
            bytes.add(prefixOfCell(cell));
            bytes.add(0xCB);
            bytes.add(displacement(cell, line) & 0xFF);
            bytes.add(code);
            return;
        }
        bytes.add(0xCB);
        bytes.add(code);
    }

    /** Разбирает все операнды строки. */
    @NotNull
    private Operand[] operandsOf(final @NotNull SourceLine line) {
        final Operand[] result = new Operand[line.operands.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = operand(line.operands.get(i), line);
        }
        return result;
    }

    /**
     * Разбирает один операнд: регистр, пара, условие, I/R, косвенная ячейка
     * либо выражение. Вид «C» общепартийный: контекст выбирает регистр или условие.
     */
    @NotNull
    private Operand operand(final @Nullable String raw, final @NotNull SourceLine line) {
        final String token = (raw == null) ? "" : raw.trim();
        if (token.isEmpty()) {
            throw new AsmError(line.lineNumber, line.instruction + ": пустой операнд");
        }
        if (token.charAt(0) == '(') {
            return indirect(token, line);
        }
        return switch (token.toUpperCase(Locale.ROOT)) {
            case REG_B -> new Operand(OPD_REG8 , 0, null, token);
            case REG_C -> new Operand(OPD_C    , 1, null, token);
            case REG_D -> new Operand(OPD_REG8 , 2, null, token);
            case REG_E -> new Operand(OPD_REG8 , 3, null, token);
            case REG_H -> new Operand(OPD_REG8 , 4, null, token);
            case REG_L -> new Operand(OPD_REG8 , 5, null, token);
            case REG_A -> new Operand(OPD_REG8 , 7, null, token);
            case REG_BC       -> new Operand(OPD_REG16, 0, null, token);
            case REG_DE       -> new Operand(OPD_REG16, 1, null, token);
            case REG_HL       -> new Operand(OPD_REG16, 2, null, token);
            case REG_SP       -> new Operand(OPD_REG16, 3, null, token);
            case REG_IX       -> new Operand(OPD_REG16, 4, null, token);
            case REG_IY       -> new Operand(OPD_REG16, 5, null, token);
            case REG_AF       -> new Operand(OPD_REG16, 6, null, token);
            case REG_AF_PRIME -> new Operand(OPD_REG16, 7, null, token);
            case COND_NZ -> new Operand(OPD_COND , 0, null, token);
            case COND_Z  -> new Operand(OPD_COND , 1, null, token);
            case COND_NC -> new Operand(OPD_COND , 2, null, token);
            case COND_PO -> new Operand(OPD_COND , 4, null, token);
            case COND_PE -> new Operand(OPD_COND , 5, null, token);
            case COND_P  -> new Operand(OPD_COND , 6, null, token);
            case COND_M  -> new Operand(OPD_COND , 7, null, token);
            case REG_I -> new Operand(OPD_REG_I, 0, null, token);
            case REG_R -> new Operand(OPD_REG_R, 0, null, token);
            default    -> new Operand(OPD_IMM  , 0, token, token);
        };
    }

    /**
     * Требует 8-битный регистр; вид «C» годится как регистр (слот 1).
     * Там, где нужен не регистр, а условие C, контекст вызывает {@link #wantCond}.
     */
    private int wantReg8(final @Nullable Operand opd, final @NotNull SourceLine line, final @NotNull String what) {
        if (opd != null) {
            if (opd.fKind == OPD_REG8) {
                return opd.fReg;
            }
            if (opd.fKind == OPD_C) {
                return 1;
            }
        }
        throw new AsmError(line.lineNumber, what + ": не 8-битный регистр '" + ((opd == null) ? "" : opd.fText) + "'");
    }

    /** Требует условие перехода; вид «C» даёт условие C (номер 3) — двойник регистра C. */
    private int wantCond(final @Nullable Operand opd, final @NotNull SourceLine line, final @NotNull String what) {
        if (opd != null) {
            if (opd.fKind == OPD_COND) {
                return opd.fReg;
            }
            if (opd.fKind == OPD_C) {
                return 3;
            }
        }
        throw new AsmError(line.lineNumber, what + ": не условие '" + ((opd == null) ? "" : opd.fText) + "'");
    }

    /**
     * Смещение (IX+d)/(IY+d): знаковый байт -128..127. Диапазон контролируется
     * только когда значения уже сошлись: промежуточные раунды подставляют нули,
     * и ложная тревога по ещё не определённым именам не нужна.
     */
    private int displacement(final @NotNull Operand opd, final @NotNull SourceLine line) {
        if (opd.fExpr == null) {
            return 0; // (IX)
        }
        final int value = evalExpr(opd.fExpr, line.lineNumber);
        if (strictMode && !unresolvedRef && ((value < -128) || (value > 127))) {
            throw new AsmError(line.lineNumber, "смещение вне диапазона -128..127: " + value);
        }
        return value;
    }

    /** Адрес из косвенного (nn): строгие границы 0..FFFF, строки запрещены. */
    private int memAddress(final @NotNull Operand opd, final @NotNull SourceLine line) {
        return evalAddress(noString(opd.fExpr, line), line.lineNumber);
    }

    /** Цель перехода/вызова: адрес 0..FFFF, строки запрещены. */
    private int jumpTarget(final @NotNull Operand opd, final @NotNull SourceLine line) {
        if (opd.fKind != OPD_IMM) {
            throw new AsmError(line.lineNumber, line.instruction + ": операнд не подходит '" + opd.fText + "'");
        }
        return evalAddress(noString(opd.fExpr, line), line.lineNumber);
    }

    /**
     * Строковый литерал в операнде команды запрещён: в {@code DB} это строка,
     * а в адресе/порте/номере вектора он молча превратился бы в код символа.
     */
    @NotNull
    private String noString(final @Nullable String operand, final @NotNull SourceLine line) {
        if ((operand != null) && !operand.isEmpty()) {
            final char head = operand.charAt(0);
            if ((head == '\'') || (head == '\"')) {
                throw new AsmError(line.lineNumber, "строка в операнде " + line.instruction);
            }
        }
        return (operand == null) ? "" : operand;
    }

    /**
     * Разобранный операнд команды Z80: вид, слот и текст для диагностики.
     */
    private record Operand(int fKind, int fReg, @Nullable String fExpr, @NotNull String fText) {
        boolean isReg8(final int slot) {
            return (fKind == OPD_REG8) && (fReg == slot);
        }

        boolean isReg16(final int code) {
            return (fKind == OPD_REG16) && (fReg == code);
        }

        boolean isMem(final int cell) {
            return (fKind == OPD_MEM) && (fReg == cell);
        }
    }
}
