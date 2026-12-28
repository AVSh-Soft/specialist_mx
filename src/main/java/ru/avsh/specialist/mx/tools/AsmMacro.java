package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.function.Predicate;

import static ru.avsh.specialist.mx.tools.AsmLexer.*;

/**
 * Стадия развёртки макросов общего диалекта ассемблеров {@link Asm8080} и {@link AsmZ80}:
 * определения {@code имя: macro п1,… / endm} собираются в карту, вызовы заменяются
 * сгенерированными строками с лексемной подстановкой параметров ({@code &имя} и голой
 * лексемой-именем), директива {@code local} порождает уникальные метки вида
 * {@code имя?N}, вложенные вызовы ограничены глубиной. Сами блоки {@code if}/{@code rept}
 * развёрткой не снимаются — их семантика живёт в проходах {@link AbstractAsm}.
 *
 * <p>Ошибки стадии возвращаются как синтаксические ошибки на синтетических строках,
 * вставленных перед {@code END}: при любой ошибке развёртки программа остаётся в
 * исходном виде, чтобы не выдавать каскад на полуразвёрнутом тексте.</p>
 *
 * @see AbstractAsm
 *
 * @author AVSh
 */
final class AsmMacro {
    /** Ограничение глубины вложенных вызовов макросов (защита от самовызова). */
    static final int MAX_DEPTH = 32;

    private AsmMacro() {
        //
    }

    /**
     * Разворачивает вызовы макросов в разобранной программе.
     *
     * @param program        результат {@link AsmLexer#parseLines}
     * @param allowAfPrime   режим Z80 для разбора строк тела (регистр {@code AF'})
     * @param reservedCheck  проверка зарезервированных слов целевого процессора
     * @return программа после развёртки; при ошибках стадии — исходная с диагностикой
     */
    @NotNull
    static List<SourceLine> expand(final @NotNull List<SourceLine> program,
                                   final boolean allowAfPrime,
                                   final @NotNull Predicate<String> reservedCheck) {

        final List<AsmError>       errors  = new ArrayList<>();
        final Map<String, MacroDef> defs   = new HashMap<>();
        // Тело и шапка определения не участвуют в поиске вызовов: сравнение по идентичности строк.
        final Set<SourceLine>      skipped = Collections.newSetFromMap(new IdentityHashMap<>());

        collectDefinitions(program, reservedCheck, errors, defs, skipped);
        if (errors.isEmpty()) {
            final List<SourceLine> out  = new ArrayList<>(program.size());
            final int[]            call = {0};
            for (final SourceLine line : program) {
                if (skipped.contains(line)) {
                    continue;
                }
                final MacroDef def = (line.syntaxError == null) ? defs.get(line.upperInstruction()) : null;
                if (def == null) {
                    out.add(line);
                } else {
                    expandInvocation(def, line, 1, defs, allowAfPrime, reservedCheck, call, errors, out);
                }
            }
            if (errors.isEmpty()) {
                return out;
            }
        }
        return withErrors(program, errors);
    }

    /** Собирает определения макросов; диапазоны строк определения помечает пропущенными. */
    private static void collectDefinitions(final @NotNull List<SourceLine> program,
                                           final @NotNull Predicate<String> reservedCheck,
                                           final @NotNull List<AsmError> errors,
                                           final @NotNull Map<String, MacroDef> defs,
                                           final @NotNull Set<SourceLine> skipped) {

        int i = 0;
        // Глубина верхних rept: их endm закрывают блок повтора, а не считаются висячими.
        int reptDepth = 0;
        while (i < program.size()) {
            final SourceLine line = program.get(i);
            final String op = line.upperInstruction();
            if (DIR_REPT.equals(op)) {
                reptDepth++;
                i++;
                continue;
            }
            if (DIR_ENDM.equals(op)) {
                if (reptDepth > 0) {
                    reptDepth--;
                } else {
                    errors.add(new AsmError(line.lineNumber, "endm без определения макроса"));
                }
                i++;
                continue;
            }
            if (!DIR_MACRO.equals(op)) {
                i++;
                continue;
            }
            if ((line.syntaxError != null) && (line.labelName == null)) {
                errors.add(line.syntaxError);
            }
            if (line.labelName == null) {
                errors.add(new AsmError(line.lineNumber, "macro: требуется ИМЯ: перед директивой"));
                i++;
                continue;
            }
            // Имя макроса входит в пространство команд: вызов вытесняет мнемонику,
            // поэтому здесь полная проверка зарезервированных слов (метки-омонимы
            // с двоеточием вне макросов такой строгости не требуют).
            try {
                validateSymbolName(line.labelName, line.lineNumber, reservedCheck);
            } catch (final AsmError err) {
                errors.add(err);
            }
            final String key = line.labelName.toUpperCase(Locale.ROOT);
            if (defs.containsKey(key)) {
                errors.add(new AsmError(line.lineNumber, "повтор имени макроса '" + line.labelName + "'"));
            }
            final MacroDef def = new MacroDef(line.labelName, line.lineNumber);
            defs.putIfAbsent(key, def);
            for (final String param : line.operands) {
                // Имя формального параметра — плейсхолдер тела, а не символ программы:
                // корпус зовёт параметры hl, bc, sp — полная проверка зарезервированных
                // слов их бы отвергла; достаточно корректного идентификатора.
                final String pname = param.trim();
                if (!isValidIdent(pname)) {
                    errors.add(new AsmError(line.lineNumber, "плохое имя '" + pname + "'"));
                } else {
                    def.params.add(pname);
                }
            }
            skipped.add(line);

            int depth = 1;
            int j = i + 1;
            while (j < program.size()) {
                final SourceLine bodyLine = program.get(j);
                final String bodyOp = bodyLine.upperInstruction();
                // Весь диапазон определения, включая закрывающий endm, из программы уходит.
                skipped.add(bodyLine);
                boolean closed = false;
                switch (bodyOp) {
                    case DIR_REPT ->
                        // rept/endm внутри тела: закрывающий endm определения — следующий после пары.
                            depth++;
                    case DIR_MACRO -> {
                        depth++;
                        errors.add(new AsmError(bodyLine.lineNumber, "вложенные определения макросов не поддерживаются"));
                    }
                    case DIR_ENDM -> {
                        depth--;
                        closed = depth == 0;
                    }
                    default -> {
                        // обычная строка тела макроса
                    }
                }
                if (closed) {
                    break;
                }
                def.bodyNos.add(bodyLine.lineNumber);
                def.bodyTexts.add(bodyLine.rawLine);
                j++;
            }
            if (j >= program.size()) {
                errors.add(new AsmError(def.defLine, "macro " + def.name + ": незакрытый endm"));
            }
            i = j + 1;
        }
    }

    /**
     * Разворачивает один вызов макроса: подстановка аргументов, уникальные локальные
     * метки, пере-разбор строк тела; вложенные вызовы обрабатываются рекурсивно.
     */
    private static void expandInvocation(final @NotNull MacroDef def,
                                         final @NotNull SourceLine call,
                                         final int depth,
                                         final @NotNull Map<String, MacroDef> defs,
                                         final boolean allowAfPrime,
                                         final @NotNull Predicate<String> reservedCheck,
                                         final int[] callCounter,
                                         final @NotNull List<AsmError> errors,
                                         final @NotNull List<SourceLine> out) {

        if (depth > MAX_DEPTH) {
            errors.add(new AsmError(call.lineNumber,
                    "превышена глубина вложенности макросов (" + MAX_DEPTH + ")"));
            return;
        }
        final List<String> args = splitArgs(call);
        if (args.size() != def.params.size()) {
            errors.add(new AsmError(call.lineNumber, "макрос " + def.name + ": требует "
                    + def.params.size() + " аргумент(ов), есть " + args.size()));
            return;
        }
        final int serial = ++callCounter[0];

        final Map<String, String> bareParams = new HashMap<>(); // голая лексема-имя -> аргумент
        final Map<String, String> ampParams  = new HashMap<>(); // &имя -> аргумент или local
        for (int k = 0; k < def.params.size(); k++) {
            final String key = def.params.get(k).toLowerCase(Locale.ROOT);
            bareParams.put(key, args.get(k));
            ampParams .put(key, args.get(k));
        }
        collectLocals(def, serial, allowAfPrime, reservedCheck, ampParams, errors);

        String pendingDirective = null;
        for (int bi = 0; bi < def.bodyNos.size(); bi++) {
            final int bodyNo = def.bodyNos.get(bi);
            String text = substitute(def.bodyTexts.get(bi), bareParams, ampParams);
            if (pendingDirective != null) {
                if (text.isEmpty()) {
                    continue;
                }
                text = mergePendingList(text, pendingDirective);
            }
            final SourceLine gen = new SourceLine(bodyNo, text);
            gen.origin = call;
            try {
                // startsAtCol1 = false: исходный отступ строки тела не сохранился
                // (rawLine хранится обрезанным), и признак колонки 1 вывелся бы
                // неверно; метки в теле различаются по двоеточию.
                pendingDirective = parseSingleLine(text, bodyNo, false,
                        allowAfPrime, reservedCheck, gen);
            } catch (final AsmError err) {
                gen.syntaxError = err;
            }
            // Директива local — метка тела, в программу не попадает; имена уже подставлены.
            if (DIR_LOCAL.equals(gen.upperInstruction())) {
                pendingDirective = null;
                continue;
            }
            final MacroDef nested = ((gen.syntaxError == null) && (gen.instruction != null))
                    ? defs.get(gen.upperInstruction())
                    : null;
            if (nested != null) {
                expandInvocation(nested, gen, depth + 1, defs, allowAfPrime, reservedCheck,
                        callCounter, errors, out);
                continue;
            }
            out.add(gen);
        }
    }

    /** Собирает имена local тела и кладёт в карту ссылок {@code &имя -> имя?N}. */
    private static void collectLocals(final @NotNull MacroDef def,
                                      final int serial,
                                      final boolean allowAfPrime,
                                      final @NotNull Predicate<String> reservedCheck,
                                      final @NotNull Map<String, String> ampParams,
                                      final @NotNull List<AsmError> errors) {

        for (int bi = 0; bi < def.bodyNos.size(); bi++) {
            final int no = def.bodyNos.get(bi);
            final String text = def.bodyTexts.get(bi);
            final SourceLine probe = new SourceLine(no, text);
            try {
                parseSingleLine(text, no, false, allowAfPrime, reservedCheck, probe);
            } catch (final AsmError _) {
                continue;
            }
            if (!DIR_LOCAL.equals(probe.upperInstruction())) {
                continue;
            }
            for (final String name : probe.operands) {
                // local-имя превращается в символ имя?N — проверяем только идентификатор.
                if (!isValidIdent(name)) {
                    errors.add(new AsmError(no, "плохое имя '" + name + "'"));
                } else {
                    ampParams.put(name.toLowerCase(Locale.ROOT), name + '?' + serial);
                }
            }
        }
    }

    /**
     * Лексемная подстановка: голая лексема-имя параметра или {@code &имя} заменяется
     * текстом аргумента; строковые литералы копируются как есть.
     */
    @NotNull
    private static String substitute(final @NotNull String text,
                                     final @NotNull Map<String, String> bareParams,
                                     final @NotNull Map<String, String> ampParams) {

        final StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            final char ch = text.charAt(i);
            if ((ch == '\'') || (ch == '\"')) {
                out.append(ch);
                i++;
                while (i < text.length()) {
                    final char c = text.charAt(i);
                    out.append(c);
                    i++;
                    if (c == ch) {
                        if ((i < text.length()) && (text.charAt(i) == ch)) {
                            out.append(ch);
                            i++;
                        } else {
                            break;
                        }
                    }
                }
            } else if (ch == '&') {
                final int start = ++i;
                while ((i < text.length()) && isIdentChar(text.charAt(i))) {
                    i++;
                }
                final String rep = ampParams.get(text.substring(start, i).toLowerCase(Locale.ROOT));
                if (rep != null) {
                    out.append(rep);
                } else {
                    // Ссылка на неизвестное имя остаётся как есть — её поймает разбор выражения.
                    out.append('&');
                    i = start;
                }
            } else if (isIdentStart(ch)) {
                final int start = i;
                while ((i < text.length()) && isIdentChar(text.charAt(i))) {
                    i++;
                }
                final String word = text.substring(start, i);
                final String rep = bareParams.get(word.toLowerCase(Locale.ROOT));
                out.append((rep != null) ? rep : word);
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    /**
     * Разделяет хвост строки вызова на аргументы: запятые верхнего уровня,
     * кавычки и угловые скобки защищают вложенные запятые; внешние {@code <…>}
     * снимаются. Число аргументов проверяет вызывающий.
     */
    @NotNull
    private static List<String> splitArgs(final @NotNull SourceLine call) {
        final String s = call.rawLine;
        int pos = 0;
        if ((call.labelName != null) && s.startsWith(call.labelName)) {
            pos = call.labelName.length();
            if ((pos < s.length()) && (s.charAt(pos) == ':')) {
                pos++;
            }
        }
        while ((pos < s.length()) && Character.isWhitespace(s.charAt(pos))) {
            pos++;
        }
        if ((call.instruction != null)
                && s.regionMatches(true, pos, call.instruction, 0, call.instruction.length())) {
            pos += call.instruction.length();
            while ((pos < s.length()) && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        final List<String> args = new ArrayList<>();
        final StringBuilder cur = new StringBuilder();
        int angleDepth = 0;
        char quote = 0;
        int i = pos;
        while (i < s.length()) {
            final char ch = s.charAt(i);
            if (quote != 0) {
                cur.append(ch);
                if (ch == quote) {
                    if ((i + 1 < s.length()) && (s.charAt(i + 1) == quote)) {
                        cur.append(quote);
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                i++;
            } else if ((ch == '\'') || (ch == '\"')) {
                quote = ch;
                cur.append(ch);
                i++;
            } else if (ch == '<') {
                angleDepth++;
                cur.append(ch);
                i++;
            } else if (ch == '>') {
                if (angleDepth > 0) {
                    angleDepth--;
                }
                cur.append(ch);
                i++;
            } else if ((ch == ',') && (angleDepth == 0)) {
                addArg(args, cur.toString());
                cur.setLength(0);
                i++;
            } else {
                cur.append(ch);
                i++;
            }
        }
        addArg(args, cur.toString());
        return args;
    }

    /** Добавляет аргумент, если он непуст; внешние угловые скобки снимаются. */
    private static void addArg(final @NotNull List<String> args, final @NotNull String raw) {
        final String arg = unwrapAngles(raw.trim());
        if (!arg.isEmpty()) {
            args.add(arg);
        }
    }

    /** Снимает одну пару внешних угловых скобок, если она охватывает весь аргумент. */
    @NotNull
    private static String unwrapAngles(final @NotNull String arg) {
        if ((arg.length() < 2) || (arg.charAt(0) != '<') || (arg.charAt(arg.length() - 1) != '>')) {
            return arg;
        }
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < arg.length(); i++) {
            final char ch = arg.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                }
            } else if ((ch == '\'') || (ch == '\"')) {
                quote = ch;
            } else if (ch == '<') {
                depth++;
            } else if (ch == '>') {
                depth--;
                if (depth == 0) {
                    return (i == arg.length() - 1) ? arg.substring(1, arg.length() - 1).trim() : arg;
                }
            }
        }
        return arg;
    }

    /** Продолжение списка DB/DW по висячей запятой внутри тела — как в {@link AsmLexer#parseLines}. */
    @NotNull
    private static String mergePendingList(final @NotNull String next, final @NotNull String pendingDirective) {
        String body = next;
        if (   body.regionMatches(true, 0, pendingDirective, 0, pendingDirective.length())
            && (   (body.length() == pendingDirective.length())
                || Character.isWhitespace(body.charAt(pendingDirective.length())))) {
            body = body.substring(pendingDirective.length()).trim();
        }
        return "    " + pendingDirective + ' ' + body;
    }

    /** Ошибки стадии возвращаются как диагностика на синтетических строках перед END. */
    @NotNull
    private static List<SourceLine> withErrors(final @NotNull List<SourceLine> program,
                                               final @NotNull List<AsmError> errors) {

        final List<SourceLine> res = new ArrayList<>(program.size() + errors.size());
        res.addAll(program);
        int insertPos = res.size();
        if (!res.isEmpty() && DIR_END.equals(res.getLast().upperInstruction())) {
            insertPos--;
        }
        for (final AsmError err : errors) {
            final SourceLine sl = new SourceLine(err.getLine(), "");
            sl.syntaxError = err;
            res.add(insertPos++, sl);
        }
        return res;
    }

    /** Определение макроса: имя, формальные параметры и тело — исходный текст строк. */
    private static final class MacroDef {
        final String        name;
        final int           defLine ;
        final List<String>  params   = new ArrayList<>();
        final List<Integer> bodyNos  = new ArrayList<>();
        final List<String>  bodyTexts= new ArrayList<>();

        MacroDef(final @NotNull String name, final int defLine) {
            this.name    = name;
            this.defLine = defLine;
        }
    }
}
