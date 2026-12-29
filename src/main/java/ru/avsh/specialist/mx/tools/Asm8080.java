package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static ru.avsh.specialist.mx.tools.AsmLexer.*;
import static ru.avsh.specialist.mx.tools.AsmOpTable.*;

/**
 * Кросс-ассемблер процессора Intel 8080A (КР580ВМ80А) на базе {@link AbstractAsm}.
 * Поддерживает синтаксис CP/M с символами {@code $}, {@code ?}, {@code @} в метках,
 * директивы {@code ORG}, {@code EQU}, {@code DS}, {@code DB}, {@code DW}, строгую
 * проверку однобайтовых кодировок через {@link AsmLexer} (по умолчанию {@link #KOI8_R})
 * и общий с {@link AsmZ80} макро-диалект: {@code macro/endm} с подстановкой аргументов,
 * {@code local}, условную сборку {@code if/else/endif}, блок повтора {@code rept},
 * директиву {@code error} и операторы сравнения {@code eq/ne/lt/le/gt/ge}.
 *
 * @see AbstractAsm
 * @see AsmMacro
 * @see AsmResult
 *
 * @author AVSh
 */
public final class Asm8080 extends AbstractAsm {
    /** Кодировка исходников по умолчанию (KOI8-R). */
    public static final Charset KOI8_R = DEFAULT_CHARSET;

    private Asm8080(final @NotNull Charset cs, final @NotNull List<SourceLine> lines) {
        super(cs, lines);
    }

    /** Транслирует текст программы i8080 в бинарный образ и листинг ({@link AsmResult}). */
    @NotNull
    public static AsmResult assemble(final @NotNull String text, final @NotNull Charset cs) {
        final String src = text.startsWith("\uFEFF") ? text.substring(1) : text;
        final var parsed = AsmMacro.expand(
                parseLines(src, false, AsmOpTable::isReservedWord), false, AsmOpTable::isReservedWord);
        return new Asm8080(cs, parsed).compile();
    }

    /** Запускает ассемблер из командной строки ({@code источник [--enc имя] [-o файл] [--lst файл]}). */
    static void main(final @NotNull String[] args) {
        executeCli("Asm8080", args, Asm8080::assemble);
    }

    /** Запрещает строковый литерал в операндах адресных и портовых команд. */
    @NotNull
    private static String forbidString(final @NotNull String opd, final @NotNull SourceLine line) {
        if (!opd.isEmpty() && ((opd.charAt(0) == '\'') || (opd.charAt(0) == '\"'))) {
            throw new AsmError(line.lineNumber, "строка в операнде " + line.instruction);
        }
        return opd;
    }

    /**
     * Операнд-регистр формы АЛУ: одиночный ({@code CMP B}) либо второй
     * в полной форме документации ({@code CMP A,B}); прочее — ошибка.
     */
    @NotNull
    private static String aluArg(final @NotNull SourceLine line, final @NotNull List<String> args) {
        if (args.size() == 1) {
            return args.getFirst();
        }
        if ((args.size() == 2) && REG_A.equalsIgnoreCase(args.get(0)) && isReg8Name(args.get(1))) {
            return args.get(1);
        }
        throw new AsmError(line.lineNumber, line.instruction + ": ждал 1 операнда или форму '"
                + line.instruction + " A,r', есть " + args.size() + " операндов");
    }

    /** true = имя 8-битного регистра i8080 (с ячейкой M). */
    private static boolean isReg8Name(final @NotNull String tok) {
        return switch (tok.toUpperCase(Locale.ROOT)) {
            case REG_B, REG_C, REG_D, REG_E, REG_H, REG_L, REG_M, REG_A -> true;
            default -> false;
        };
    }

    /** Слот 8-битного регистра 0..7: B,C,D,E,H,L,M,A. */
    private static int parseReg8(final @NotNull String tok, final int lineNo) {
        return switch (tok.toUpperCase(Locale.ROOT)) {
            case REG_B -> 0;
            case REG_C -> 1;
            case REG_D -> 2;
            case REG_E -> 3;
            case REG_H -> 4;
            case REG_L -> 5;
            case REG_M -> 6;
            case REG_A -> 7;
            default -> throw new AsmError(lineNo, "не регистр '" + tok + "'");
        };
    }

    /** Слот пары 0..3: B,D,H,SP (LXI, INX/DCX/DAD). */
    private static int parseRp16(final @NotNull String tok, final int lineNo) {
        return switch (tok.toUpperCase(Locale.ROOT)) {
            case REG_B  -> 0;
            case REG_D  -> 1;
            case REG_H  -> 2;
            case REG_SP -> 3;
            default     -> throw new AsmError(lineNo, "не регистровая пара '" + tok + "'");
        };
    }

    /** Слот пары STAX/LDAX: только B и D. */
    private static int parseRpBd(final @NotNull String tok, final int lineNo) {
        return switch (tok.toUpperCase(Locale.ROOT)) {
            case REG_B -> 0;
            case REG_D -> 1;
            default    -> throw new AsmError(lineNo, "ожидалась пара B или D: '" + tok + "'");
        };
    }

    /** Слот пары PUSH/POP: B,D,H,PSW (PSW печатается четвёртой парой). */
    private static int parseRpPsw(final @NotNull String tok, final int lineNo) {
        return switch (tok.toUpperCase(Locale.ROOT)) {
            case REG_B   -> 0;
            case REG_D   -> 1;
            case REG_H   -> 2;
            case REG_PSW -> 3;
            default      -> throw new AsmError(lineNo, "не пара PUSH/POP '" + tok + "'");
        };
    }

    @Override
    protected boolean targetsZ80() {
        return false;
    }

    @Override
    void emitInstruction(final @NotNull SourceLine line) {
        final Op op = get(line.instruction);
        if (op == null) {
            throw new AsmError(line.lineNumber, "неизвестная команда '" + line.instruction + "'");
        }
        final List<String>  args  = line.operands;
        final List<Integer> bytes = new ArrayList<>();

        switch (op.fForm()) {
            case NONE, RET_CC -> {
                checkOperandCount(line, 0);
                bytes.add(op.fBase());
            }
            case ALU_R -> {
                if ((args.size() == 2) && REG_A.equalsIgnoreCase(args.get(0)) && !isReg8Name(args.get(1))) {
                    bytes.add(op.fBase() + 0x46);
                    bytes.add(evalByte(args.get(1), line.lineNumber));
                } else if ((args.size() == 1) && !isReg8Name(args.get(0))) {
                    bytes.add(op.fBase() + 0x46);
                    bytes.add(evalByte(args.getFirst(), line.lineNumber));
                } else {
                    bytes.add(op.fBase() | parseReg8(aluArg(line, args), line.lineNumber));
                }
            }
            case ALU_I -> {
                bytes.add(op.fBase());
                bytes.add(evalByte(aluArg(line, args), line.lineNumber));
            }
            case MOV -> {
                checkOperandCount(line, 2);
                final int d = parseReg8(args.get(0), line.lineNumber);
                final int s = parseReg8(args.get(1), line.lineNumber);
                if ((d == 6) && (s == 6)) {
                    throw new AsmError(line.lineNumber, "MOV M,M запрещён (это код HLT)");
                }
                bytes.add(0x40 | (d << 3) | s);
            }
            case MVI -> {
                checkOperandCount(line, 2);
                bytes.add(0x06 | (parseReg8(args.get(0), line.lineNumber) << 3));
                bytes.add(evalByte(args.get(1), line.lineNumber));
            }
            case LXI -> {
                checkOperandCount(line, 2);
                bytes.add(0x01 | (parseRp16(args.get(0), line.lineNumber) << 4));
                addWord(bytes, evalWord(args.get(1), line.lineNumber));
            }
            case RP_BD -> {
                checkOperandCount(line, 1);
                bytes.add(op.fBase() | (parseRpBd(args.getFirst(), line.lineNumber) << 4));
            }
            case RP16 -> {
                checkOperandCount(line, 1);
                bytes.add(op.fBase() | (parseRp16(args.getFirst(), line.lineNumber) << 4));
            }
            case RP2 -> {
                checkOperandCount(line, 1);
                bytes.add(op.fBase() | (parseRpPsw(args.getFirst(), line.lineNumber) << 4));
            }
            case INC_DEC -> {
                checkOperandCount(line, 1);
                bytes.add(op.fBase() | (parseReg8(args.getFirst(), line.lineNumber) << 3));
            }
            case ADDR -> {
                checkOperandCount(line, 1);
                bytes.add(op.fBase());
                addWord(bytes, evalAddress(forbidString(args.getFirst(), line), line.lineNumber));
            }
            case RST -> {
                checkOperandCount(line, 1);
                final int n = evalExpr(forbidString(args.getFirst(), line), line.lineNumber);
                if ((n < 0) || (n > 7)) {
                    throw new AsmError(line.lineNumber, "RST: номер вне 0..7: " + n);
                }
                bytes.add(0xC7 | (n << 3));
            }
            case PORT -> {
                checkOperandCount(line, 1);
                bytes.add(op.fBase());
                bytes.add(evalByte(forbidString(args.getFirst(), line), line.lineNumber));
            }
            default -> throw new AsmError(line.lineNumber, "неподдержанная форма команды " + line.instruction);
        }
        emitBytes(line, bytes);
    }
}

