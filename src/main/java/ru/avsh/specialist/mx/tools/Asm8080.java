package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * Двухпроходный ассемблер процессора Intel 8080A (КР580ВМ80А).
 *
 * <p>Самостоятельный консольный инструмент трансляции больших исходников
 * (BIOS CP/M, RAMFOS, загрузчики) в бинарный образ. Снимает ограничения
 * старого Turbo Pascal-ассемблера: длина строк не ограничена, поддержаны
 * директивы {@code DW} и {@code DS}, разрешено несколько {@code ORG}.</p>
 *
 * <h2>Как выполнить трансляцию</h2>
 * <pre>
 * java -cp путь/к/specialist_mx.jar ru.avsh.specialist.mx.tools.Asm8080 файл.asm \
 *      --enc koi8-r -o файл.bin --lst файл.lst
 * </pre>
 *
 * <p>Подойдёт любой JDK 8 или новее: класс входит в JAR эмулятора, собираемый
 * {@code mvn -DskipTests package}; при работе из каталога исходников вместо JAR
 * можно указать classpath {@code target/classes}.</p>
 *
 * <ul>
 *   <li>{@code источник} — путь к файлу исходника;</li>
 *   <li>{@code --enc имя} — кодировка исходника и строк {@code DB}
 *       (по умолчанию {@code koi8-r}; годится любое имя из java.nio.charset,
 *       например {@code cp1251}, {@code utf-8});</li>
 *   <li>{@code -o файл.bin} — куда писать бинарный образ
 *       (по умолчанию рядом с исходником, расширение {@code .bin});</li>
 *   <li>{@code --lst файл.lst} — листинг (адрес, байты, исходные строки,
 *       таблица символов) в UTF-8; без параметра листинг не пишется.</li>
 * </ul>
 *
 * <h2>Принятый синтаксис (CP/M-стиль)</h2>
 * <ul>
 *   <li>конец строки: CRLF, CR или LF; комментарий после {@code ;} вне строковых
 *       литералов; пробелы и табуляции свободно;</li>
 *   <li>метка: {@code ИМЯ:} в начале строки (можно слитно с командой),
 *       отдельно стоящее имя или имя в первой колонке без двоеточия;
 *       имена чувствительны к регистру ({@code K00} и {@code k00} — разные);</li>
 *   <li>значение: {@code ИМЯ:EQU выражение} или {@code ИМЯ EQU выражение};
 *       ссылки вперёд разрешены — определения EQU разрешаются итеративно;</li>
 *   <li>директивы: {@code ORG} (можно несколько), {@code EQU},
 *       {@code DB}/{@code DEFB}, {@code DW}/{@code DEFW},
 *       {@code DS}/{@code DEFS} (резерв n байтов нулями),
 *       {@code END} (трансляция прекращается);</li>
 *   <li>{@code DB} принимает числа, выражения и строки в апострофах или кавычках
 *       ({@code ''} и {@code ""} внутри = сам ограничитель); незакрытая запятая
 *       в конце строки продолжает список на следующей строке
 *       (повторное ключевое слово пропускается);</li>
 *   <li>числа: десятичные (суффикс {@code D}/{@code d} допустим),
 *       шестнадцатеричные с суффиксом {@code h}/{@code H} ({@code 0DA00h};
 *       буквенное начало допускается — {@code FFh}), двоичные с суффиксом
 *       {@code b}/{@code B} — только цифры 0/1 ({@code 0101011b}); набор форм
 *       как в TASM, его десятичный предел 32767 здесь не воспроизводится;</li>
 *   <li>символьные литералы в выражениях: {@code 'A'} — код байта в кодировке
 *       исходника; многосимвольный литерал даёт первый байт
 *       ({@code 'asdetfd'} = 61h), пустой {@code ''} — ноль, как в TASM;</li>
 *   <li>выражения: {@code + - * / MOD AND OR XOR}, скобки, унарный минус,
 *       символ {@code $} = текущий адрес;</li>
 *   <li>зарезервированные сокращения встроенных ассемблеров RAMFOS (asm/masm):
 *       {@code C<xx>} = 0C800h+xxh (подпрограммы монитора) и
 *       {@code T<xx>} = 0F800h+xxh (функции ОС RAM-диска), xx — ровно две
 *       шестнадцатеричные цифры; действуют, только если имя не определено
 *       меткой или EQU ({@code JMP C18} — вход монитора 0C818h);</li>
 *   <li>мнемоники не зависят от регистра; недокументированные коды i8080
 *       ({@code CB}, {@code D9}, {@code DD}/{@code ED}/{@code FD},
 *       {@code NOP 08h..38h}) не кодируются — задавайте такие байты
 *       через {@code DB}.</li>
 * </ul>
 *
 * <p>Образ собирается непрерывным от младшего до старшего записанного адреса;
 * области {@code DS} считаются резервом (нули в образе), прочие пропуски —
 * ошибка «дыра». Мнемоники {@code MOV M,M} нет — этот код занят {@code HLT}.</p>
 *
 * @author AVSh
 */
public final class Asm8080 {

    /** Максимум раундов разрешения зависимостей EQU/DS. */
    private static final int MAX_ROUNDS = 32;

    /** Наибольшее число байтов в одной строке листинга. */
    private static final int LISTING_BYTES = 8;

    /** Формат печати 16-битного числа: четыре hex-цифры с суффиксом «h». */
    private static final String HEX16_FMT = "%04Xh";

    //=-= Поля =-=

    private final Charset fCharset;
    private final List<Stmt> fStmts;
    private final Map<String, Integer> fSymbols = new TreeMap<>();
    private final TreeMap<Integer, Integer> fImage = new TreeMap<>();
    /** Зарезервированные DS-диапазоны: {начало, длина}. */
    private final List<int[]> fReserved = new ArrayList<>();
    private final List<String> fListing = new ArrayList<>();
    private final LinkedHashSet<String> fErrors = new LinkedHashSet<>();

    private int fPc;
    private boolean fStrict;
    private boolean fEmit;

    private Asm8080(@NotNull final Charset charset, @NotNull final List<Stmt> stmts) {
        fCharset = charset;
        fStmts = stmts;
    }

    /**
     * Транслирует исходник.
     *
     * @param source  текст исходника
     * @param charset кодировка исходника и строковых литералов
     * @return результат трансляции (образ валиден только при отсутствии ошибок)
     */
    @NotNull
    public static Result assemble(@NotNull final String source, @NotNull final Charset charset) {
        final String clean = source.startsWith("\uFEFF") ? source.substring(1) : source;
        final Asm8080 asm = new Asm8080(charset, parse(clean));

        String signature = asm.signature();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            asm.runPass(false, false);
            if (signature.equals(asm.signature())) {
                break;
            }
            signature = asm.signature();
        }
        if (!signature.equals(asm.signature())) {
            asm.fErrors.add("зависимости EQU/DS не сходятся за " + MAX_ROUNDS + " проходов");
        }

        asm.runPass(true, false);
        asm.runPass(true, true);

        final byte[] image = asm.buildBlob();
        return new Result(image, image.length == 0 ? 0 : asm.fImage.firstKey(),
                new TreeMap<>(asm.fSymbols), new ArrayList<>(asm.fListing),
                new ArrayList<>(asm.fErrors));
    }

    /**
     * Консольный запуск.
     *
     * <pre>Asm8080 источник [--enc имя] [-o файл.bin] [--lst файл.lst]</pre>
     *
     * @param args параметры командной строки
     */
    public static void main(@NotNull final String[] args) {
        try {
            runMain(args);
        } catch (final UsageError e) {
            System.err.println(e.getMessage());
            System.exit(2);
        } catch (final IOException e) {
            System.err.println(toLatin("ошибка ввода-вывода: " + e.getMessage()));
            System.exit(2);
        }
    }

    //=-= API =-=

    private static void runMain(@NotNull final String[] args) throws IOException {
        String srcPath = null;
        String outPath = null;
        String lstPath = null;
        String encName = "koi8-r";
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--enc":
                    if (++i >= args.length) {
                        throw new UsageError("--enc требует имя кодировки");
                    }
                    encName = args[i];
                    break;
                case "-o":
                    if (++i >= args.length) {
                        throw new UsageError("-o требует имя файла");
                    }
                    outPath = args[i];
                    break;
                case "--lst":
                    if (++i >= args.length) {
                        throw new UsageError("--lst требует имя файла");
                    }
                    lstPath = args[i];
                    break;
                default:
                    if (args[i].startsWith("-")) {
                        throw new UsageError("неизвестный параметр " + args[i]);
                    }
                    if (srcPath != null) {
                        throw new UsageError("задано несколько исходников");
                    }
                    srcPath = args[i];
                    break;
            }
        }
        if (srcPath == null) {
            throw new UsageError("использование: Asm8080 источник [--enc имя] [-o файл.bin] [--lst файл.lst]");
        }

        final Charset charset;
        try {
            charset = Charset.forName(encName);
        } catch (final Exception e) {
            throw new UsageError("кодировка '" + encName + "' неизвестна");
        }

        final Path path = Paths.get(srcPath);
        final Result result = assemble(new String(Files.readAllBytes(path), charset), charset);

        if (!result.isOk()) {
            for (final String error : result.getErrors()) {
                System.err.println(toLatin(error));
            }
            System.err.println("FAIL: " + result.getErrors().size() + " error(s)");
            System.exit(1);
        }

        if (outPath == null) {
            final String name = path.getFileName().toString();
            final int dot = name.lastIndexOf('.');
            outPath = (dot > 0 ? name.substring(0, dot) : name) + ".bin";
        }
        final Path out = outputPath(path, outPath);
        Files.write(out, result.getImage());
        System.out.println("OK origin=" + fmtHex(result.getOrigin())
                + " size=" + result.getImage().length
                + " end=" + fmtHex(result.getOrigin() + result.getImage().length - 1)
                + " symbols=" + result.getSymbols().size() + " -> " + out);

        if (lstPath != null) {
            final List<String> lines = new ArrayList<>();
            lines.add("; Asm8080: " + srcPath);
            lines.addAll(result.getListing());
            Files.write(outputPath(path, lstPath), lines, StandardCharsets.UTF_8);
        }
    }

    /**
     * Путь результата: голое имя файла кладётся рядом с исходником;
     * путь с разделителем каталогов (или абсолютный) берётся как написано.
     */
    @NotNull
    private static Path outputPath(@NotNull final Path source, @NotNull final String name) {
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || Paths.get(name).isAbsolute()) {
            return Paths.get(name);
        }
        return source.resolveSibling(name);
    }

    /** Переводит кириллические сообщения диагностики в латиницу для консоли. */
    @NotNull
    private static String toLatin(@NotNull final String message) {
        return message
                .replace("строка", "line")
                .replace("неизвестный символ", "unknown symbol")
                .replace("повтор имени", "duplicate symbol")
                .replace("плохое имя", "bad symbol name")
                .replace("неизвестная команда", "unknown mnemonic")
                .replace("неподдержанная форма команды", "unsupported operand form")
                .replace("испорченная строка", "malformed string")
                .replace("не байт", "not a byte")
                .replace("не слово", "not a 16-bit word")
                .replace("двоичное число не помещается", "binary number too long")
                .replace("адрес", "address")
                .replace("некорректен", "out of range")
                .replace("пустой элемент списка", "empty item of list")
                .replace("строка в DW", "string in DW")
                .replace("лишние операнды", "extra operands")
                .replace("ждал", "expected")
                .replace("операндов", "operands")
                .replace("требует", "requires")
                .replace("зарезервированное имя", "reserved name")
                .replace("пустая метка", "empty label")
                .replace("MOV M,M запрещён (это код HLT)", "MOV M,M is illegal (it is HLT)")
                .replace("RST: номер вне 0..7", "RST index out of 0..7")
                .replace("DS: некорректный размер", "DS: bad size")
                .replace("дыра", "hole")
                .replace("образ пуст", "image is empty")
                .replace("образ не заполнялся", "nothing was generated")
                .replace("зависимости EQU/DS не сходятся", "EQU/DS dependencies do not settle");
    }

    /** Разбирает текст исходника в список statements (до END включительно). */
    @NotNull
    private static List<Stmt> parse(@NotNull final String source) {
        final String[] rawLines = source.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        final List<Stmt> result = new ArrayList<>();
        String contDirective = null;
        for (int i = 0; i < rawLines.length; i++) {
            String line = rawLines[i];
            if (contDirective != null) {
                line = applyContinuation(line, contDirective);
                contDirective = null;
            }
            final String stripped = stripComment(line).trim();
            final StatementParts parts = statement(stripped, i + 1);
            final Stmt stmt = new Stmt(i + 1, stripped);
            stmt.fLabel = parts.fLabel;
            stmt.fOpcode = parts.fOpcode;
            stmt.fArgs.addAll(parts.fArgs);
            result.add(stmt);
            if ("END".equals(parts.fOpcodeUpper)) {
                break;
            }
            if (parts.fContDirective != null) {
                contDirective = parts.fContDirective;
            }
        }
        return result;
    }

    /** Обрезает комментарий с учётом строковых литералов. */
    @NotNull
    private static String stripComment(@NotNull final String line) {
        final StringBuilder out = new StringBuilder(line.length());
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            final char ch = line.charAt(i);
            if (quote != 0) {
                out.append(ch);
                if (ch == quote) {
                    if (i + 1 < line.length() && line.charAt(i + 1) == quote) {
                        out.append(quote);
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (ch == ';') {
                break;
            } else {
                if (ch == '\'' || ch == '\"') {
                    quote = ch;
                }
                out.append(ch);
            }
        }
        return out.toString();
    }

    /** Собирает строку-продолжение списка DB/DW после висячей запятой. */
    @NotNull
    private static String applyContinuation(@NotNull final String line, @NotNull final String directive) {
        String body = line.trim();
        if (body.regionMatches(true, 0, directive, 0, directive.length())) {
            body = body.substring(directive.length()).trim();
        }
        return "    " + directive + ' ' + body;
    }

    //=-= Разбор =-=

    /** Разбирает очищенную строку на метку, мнемонику и операнды. */
    @NotNull
    private static StatementParts statement(@NotNull final String line, final int lineNo) {
        final StatementParts parts = new StatementParts();
        final List<String> words = splitWords(line);
        if (words.isEmpty()) {
            return parts;
        }

        // Метка: NAME: слитно, NAME: отдельно или NAME в первой колонке
        String first = words.get(0);
        if (first.endsWith(":") && first.length() > 1) {
            parts.fLabel = first.substring(0, first.length() - 1);
            checkName(parts.fLabel, lineNo);
            words.remove(0);
        } else {
            final int colon = first.indexOf(':');
            if (colon > 0) {
                parts.fLabel = first.substring(0, colon);
                checkName(parts.fLabel, lineNo);
                final String rest = first.substring(colon + 1);
                if (rest.isEmpty()) {
                    words.remove(0);
                } else {
                    words.set(0, rest);
                }
            } else if (!isKeyword(first) && looksLikeName(first)) {
                parts.fLabel = first;
                checkName(parts.fLabel, lineNo);
                words.remove(0);
            }
        }

        if (words.isEmpty()) {
            return parts;
        }

        parts.fOpcode = words.get(0);
        parts.fOpcodeUpper = parts.fOpcode.toUpperCase();
        words.remove(0);

        // Операнды: слова между запятыми (запятая всегда отдельным словом);
        // пробелы внутри операнда восстанавливаются, запятые — нет.
        final String opcodeUpper = parts.fOpcodeUpper;
        List<String> args = parts.fArgs;
        StringBuilder current = null;
        boolean sawComma = false;
        for (final String word : words) {
            if (word.equals(",")) {
                if (current != null) {
                    args.add(current.toString());
                    current = null;
                }
                sawComma = true;
            } else {
                if (current == null) {
                    current = new StringBuilder(word);
                } else {
                    current.append(' ').append(word);
                }
                sawComma = false;
            }
        }
        if (current != null) {
            args.add(current.toString());
        } else if (sawComma) {
            parts.fContDirective = contDirectiveOf(opcodeUpper);
        }
        return parts;
    }

    /** Директива открытого списка для висячей запятой: DB или DW, иначе null. */
    @Nullable
    private static String contDirectiveOf(@Nullable final String opcodeUpper) {
        if ("DB".equals(opcodeUpper) || "DEFB".equals(opcodeUpper)) {
            return "DB";
        }
        if ("DW".equals(opcodeUpper) || "DEFW".equals(opcodeUpper)) {
            return "DW";
        }
        return null;
    }

    /** Похожа ли лексема на имя (для меток без двоеточия). */
    private static boolean looksLikeName(@NotNull final String word) {
        final char head = word.charAt(0);
        if (!Character.isLetter(head) && head != '_') {
            return false;
        }
        for (int i = 1; i < word.length(); i++) {
            final char ch = word.charAt(i);
            if (!Character.isLetterOrDigit(ch) && ch != '_') {
                return false;
            }
        }
        return true;
    }

    /** Занято ли слово мнемоникой или директивой (меткой быть не может). */
    private static boolean isKeyword(@NotNull final String word) {
        final String upper = word.toUpperCase();
        switch (upper) {
            case "ORG": case "END": case "EQU": case "DB": case "DEFB":
            case "DW": case "DEFW": case "DS": case "DEFS":
                return true;
            default:
                return AsmOpTable.isReservedWord(word);
        }
    }

    /** Режет строку на слова по пробелам и запятым вне строковых литералов. */
    @NotNull
    private static List<String> splitWords(@NotNull final String line) {
        final List<String> words = new ArrayList<>();
        final StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            final char ch = line.charAt(i);
            if (quote != 0) {
                cur.append(ch);
                if (ch == quote) {
                    if (i + 1 < line.length() && line.charAt(i + 1) == quote) {
                        cur.append(quote);
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (ch == '\'' || ch == '\"') {
                quote = ch;
                cur.append(ch);
            } else if (Character.isWhitespace(ch)) {
                flush(words, cur);
            } else if (ch == ',') {
                flush(words, cur);
                words.add(",");
            } else {
                cur.append(ch);
            }
        }
        flush(words, cur);
        return words;
    }

    private static void flush(@NotNull final List<String> words, @NotNull final StringBuilder cur) {
        if (cur.length() > 0) {
            words.add(cur.toString());
            cur.setLength(0);
        }
    }

    private static void checkName(@NotNull final String name, final int lineNo) {
        if (name.isEmpty()) {
            throw new AsmError(lineNo, "пустая метка");
        }
        if (!looksLikeName(name)) {
            throw new AsmError(lineNo, "плохое имя '" + name + "'");
        }
        final String upper = name.toUpperCase();
        switch (upper) {
            case "ORG": case "END": case "EQU": case "DB": case "DEFB":
            case "DW": case "DEFW": case "DS": case "DEFS":
            case "AND": case "OR": case "XOR": case "MOD":
                throw new AsmError(lineNo, "зарезервированное имя '" + name + "'");
            default:
                if (AsmOpTable.isReservedWord(name)) {
                    throw new AsmError(lineNo, "зарезервированное имя '" + name + "'");
                }
        }
    }

    private static void putWord(@NotNull final List<Integer> bytes, final int value) {
        bytes.add(value & 0xFF);
        bytes.add((value >> 8) & 0xFF);
    }

    /** Разбирает строковый литерал: снимает ограничители, разворачивает удвоение. */
    @NotNull
    private String unquote(@NotNull final String token, final int lineNo) {
        final char quote = token.charAt(0);
        if (token.length() < 2 || token.charAt(token.length() - 1) != quote) {
            throw new AsmError(lineNo, "испорченная строка " + token);
        }
        final StringBuilder out = new StringBuilder();
        for (int i = 1; i < token.length() - 1; i++) {
            final char ch = token.charAt(i);
            out.append(ch);
            if (ch == quote && i + 1 < token.length() - 1 && token.charAt(i + 1) == quote) {
                i++;
            }
        }
        return out.toString();
    }

    //=-= Пассы =-=

    /** Отпечаток состояния для проверки стабилизации между раундами. */
    @NotNull
    private String signature() {
        return fSymbols.toString();
    }

    private void requireArgs(@NotNull final Stmt stmt, final int count) {
        if (stmt.fArgs.size() != count) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": требует " + count +
                    " операнд(ов), есть " + stmt.fArgs.size());
        }
    }

    /**
     * Один проход по исходнику: вычисляет адреса и размеры; при emit
     * кодирует команды в образ и листинг.
     *
     * @param strict true = неопределённые символы считаются ошибкой,
     *               false = подставляется 0 (промежуточный раунд)
     * @param emit   true = записывать байты и листинг
     */
    private void runPass(final boolean strict, final boolean emit) {
        fPc = 0;
        fStrict = strict;
        fEmit = emit;
        fImage.clear();
        fReserved.clear();
        if (emit) {
            fListing.clear();
        }

        for (final Stmt stmt : fStmts) {
            try {
                if (visit(stmt)) {
                    break;
                }
            } catch (final AsmError e) {
                fErrors.add(e.getMessage());
            }
        }
    }

    /**
     * Обрабатывает одну разобранную строку.
     *
     * @return true = встречен END, проход завершается
     */
    private boolean visit(@NotNull final Stmt stmt) {
        if (stmt.fLabel != null) {
            if ("EQU".equals(stmt.opcodeUpper())) {
                defineEqu(stmt.fLabel, stmt);
                addListing(-1, null, stmt);
                return false;
            }
            define(stmt.fLabel, fPc, stmt.fLine);
        }

        final String opc = stmt.opcodeUpper();
        if (opc.isEmpty()) {
            addListing(-1, null, stmt);
            return false;
        }

        switch (opc) {
            case "END":
                addListing(-1, null, stmt);
                return true;

            case "ORG":
                requireArgs(stmt, 1);
                fPc = evalAddress(stmt.fArgs.get(0), stmt.fLine);
                addListing(fPc, null, stmt);
                return false;

            case "EQU":
                throw new AsmError(stmt.fLine, "EQU требует ИМЯ: и значение");

            case "DS":
            case "DEFS":
                doDs(stmt);
                return false;

            case "DB":
            case "DEFB":
                doDb(stmt);
                return false;

            case "DW":
            case "DEFW":
                doDw(stmt);
                return false;

            default:
                doInstruction(stmt);
                return false;
        }
    }

    /** Разрешает EQU от метки строки; метка задаётся параметром — вызывающий код уже проверил её непустоту. */
    private void defineEqu(@NotNull final String label, @NotNull final Stmt stmt) {
        requireArgs(stmt, 1);
        final int value = eval(stmt.fArgs.get(0), stmt.fLine);
        define(label, value, stmt.fLine);
    }

    private void doDs(@NotNull final Stmt stmt) {
        requireArgs(stmt, 1);
        final int count = evalNonNegative(stmt.fArgs.get(0), stmt.fLine, "DS");
        if (count > 0) {
            fReserved.add(new int[]{fPc, count});
        }
        final int start = fPc;
        fPc += count;
        if (fEmit) {
            addListingReserve(start, count, stmt);
        }
    }

    private void doDb(@NotNull final Stmt stmt) {
        final List<Integer> bytes = new ArrayList<>();
        for (final String raw : stmt.fArgs) {
            if (raw.isEmpty()) {
                throw new AsmError(stmt.fLine, "пустой элемент списка DB");
            }
            appendDbItem(raw, stmt.fLine, bytes);
        }
        write(stmt, bytes);
    }

    private void doDw(@NotNull final Stmt stmt) {
        final List<Integer> bytes = new ArrayList<>();
        for (final String raw : stmt.fArgs) {
            if (raw.isEmpty()) {
                throw new AsmError(stmt.fLine, "пустой элемент списка DW");
            }
            if (raw.charAt(0) == '\'' || raw.charAt(0) == '\"') {
                throw new AsmError(stmt.fLine, "строка в DW");
            }
            putWord(bytes, evalWord(raw, stmt.fLine));
        }
        write(stmt, bytes);
    }

    /** Добавляет элемент DB (строку или выражение). */
    private void appendDbItem(@NotNull final String raw, final int lineNo, @NotNull final List<Integer> bytes) {
        final char head = raw.charAt(0);
        if (head == '\'' || head == '\"') {
            final byte[] data = unquote(raw, lineNo).getBytes(fCharset);
            for (final byte b : data) {
                bytes.add(b & 0xFF);
            }
        } else {
            bytes.add(evalByte(raw, lineNo));
        }
    }

    //=-= Команды =-=

    private void doInstruction(@NotNull final Stmt stmt) {
        final AsmOpTable.Op op = AsmOpTable.get(stmt.fOpcode);
        if (op == null) {
            throw new AsmError(stmt.fLine, "неизвестная команда '" + stmt.fOpcode + "'");
        }
        final List<String> args = stmt.fArgs;
        final List<Integer> bytes = new ArrayList<>();

        switch (op.fForm) {
            case NONE:
            case RET_CC:
                expectArgs(stmt, 0);
                bytes.add(op.fBase);
                break;

            case ALU_R: {
                if (args.size() == 2 && "A".equalsIgnoreCase(args.get(0))
                        && !isRegisterName(args.get(1))) {
                    // полная форма немедленной команды: ADD A,34h == ADI 34h
                    bytes.add(op.fBase + 0x46);
                    bytes.add(evalByte(args.get(1), stmt.fLine));
                } else if (args.size() == 1 && !isRegisterName(args.get(0))) {
                    // сокращённая немедленная форма дизассемблера: SUB 34h == SUI 34h
                    bytes.add(op.fBase + 0x46);
                    bytes.add(evalByte(args.get(0), stmt.fLine));
                } else {
                    bytes.add(op.fBase | reg(aluOperand(stmt, args), stmt.fLine));
                }
                break;
            }

            case ALU_I:
                bytes.add(op.fBase);
                bytes.add(evalByte(aluOperand(stmt, args), stmt.fLine));
                break;

            case MOV: {
                expectArgs(stmt, 2);
                final int dst = reg(args.get(0), stmt.fLine);
                final int src = reg(args.get(1), stmt.fLine);
                if (dst == 6 && src == 6) {
                    throw new AsmError(stmt.fLine, "MOV M,M запрещён (это код HLT)");
                }
                bytes.add(0x40 | dst << 3 | src);
                break;
            }

            case MVI:
                expectArgs(stmt, 2);
                bytes.add(0x06 | reg(args.get(0), stmt.fLine) << 3);
                bytes.add(evalByte(args.get(1), stmt.fLine));
                break;

            case LXI:
                expectArgs(stmt, 2);
                bytes.add(0x01 | rp(args.get(0), stmt.fLine) << 4);
                putWord(bytes, evalWord(args.get(1), stmt.fLine));
                break;

            case RP_BD:
                expectArgs(stmt, 1);
                bytes.add(op.fBase | rpBd(args.get(0), stmt.fLine) << 4);
                break;

            case RP16:
                expectArgs(stmt, 1);
                bytes.add(op.fBase | rp(args.get(0), stmt.fLine) << 4);
                break;

            case RP2:
                expectArgs(stmt, 1);
                bytes.add(op.fBase | rp2(args.get(0), stmt.fLine) << 4);
                break;

            case INC_DEC:
                expectArgs(stmt, 1);
                bytes.add(op.fBase | reg(args.get(0), stmt.fLine) << 3);
                break;

            case ADDR:
                expectArgs(stmt, 1);
                bytes.add(op.fBase);
                putWord(bytes, evalAddress(args.get(0), stmt.fLine));
                break;

            case RST: {
                expectArgs(stmt, 1);
                final int n = eval(args.get(0), stmt.fLine);
                if (n < 0 || n > 7) {
                    throw new AsmError(stmt.fLine, "RST: номер вне 0..7: " + n);
                }
                bytes.add(0xC7 | n << 3);
                break;
            }

            case PORT:
                expectArgs(stmt, 1);
                bytes.add(op.fBase);
                bytes.add(evalByte(args.get(0), stmt.fLine));
                break;

            default:
                throw new AsmError(stmt.fLine, "неподдержанная форма команды " + stmt.fOpcode);
        }
        write(stmt, bytes);
    }

    private void expectArgs(@NotNull final Stmt stmt, final int count) {
        if (stmt.fArgs.size() != count) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал " + count +
                    " операндов, есть " + stmt.fArgs.size());
        }
    }

    /**
     * Операнд АЛУ: принимает и короткую форму ({@code ADD B}), и полную
     * ({@code ADD A,B} — так печатает дизассемблер).
     */
    @NotNull
    private String aluOperand(@NotNull final Stmt stmt, @NotNull final List<String> args) {
        if (args.size() == 1) {
            return args.get(0);
        }
        if (args.size() == 2 && "A".equalsIgnoreCase(args.get(0)) && isRegisterName(args.get(1))) {
            return args.get(1);
        }
        throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 1 операнда или форму '"
                + stmt.fOpcode + " A,r', есть " + args.size() + " операндов");
    }

    //=-= Регистры =-=

    private int reg(@NotNull final String token, final int lineNo) {
        switch (token.toUpperCase()) {
            case "B": return 0;
            case "C": return 1;
            case "D": return 2;
            case "E": return 3;
            case "H": return 4;
            case "L": return 5;
            case "M": return 6;
            case "A": return 7;
            default:  throw new AsmError(lineNo, "не регистр '" + token + "'");
        }
    }

    /** Проверяет, что лексема — имя регистра (B,C,D,E,H,L,M,A); регистр букв не важен. */
    private boolean isRegisterName(@Nullable final String token) {
        if (token == null) {
            return false;
        }
        switch (token.toUpperCase()) {
            case "B": case "C": case "D": case "E":
            case "H": case "L": case "M": case "A":
                return true;
            default:
                return false;
        }
    }

    private int rp(@NotNull final String token, final int lineNo) {
        switch (token.toUpperCase()) {
            case "B":  return 0;
            case "D":  return 1;
            case "H":  return 2;
            case "SP": return 3;
            default:   throw new AsmError(lineNo, "не регистровая пара '" + token + "'");
        }
    }

    private int rpBd(@NotNull final String token, final int lineNo) {
        switch (token.toUpperCase()) {
            case "B": return 0;
            case "D": return 1;
            default:  throw new AsmError(lineNo, "ожидалась пара B или D: '" + token + "'");
        }
    }

    private int rp2(@NotNull final String token, final int lineNo) {
        switch (token.toUpperCase()) {
            case "B":   return 0;
            case "D":   return 1;
            case "H":   return 2;
            case "PSW": return 3;
            default:    throw new AsmError(lineNo, "не пара PUSH/POP '" + token + "'");
        }
    }

    //=-= Выражения =-=

    /**
     * Вычисляет выражение с текущими символами. Значения — знаковый int;
     * диапазоны проверяют потребители ({@code DB}, адреса).
     *
     * @throws AsmError при синтаксической ошибке; в строгом проходе и при
     *                  неизвестном символе
     */
    private int eval(@NotNull final String expression, final int lineNo) {
        return new Expr(expression, lineNo, fPc).evaluate();
    }

    private int evalByte(@NotNull final String expression, final int lineNo) {
        final int value = eval(expression, lineNo);
        if (value < -256 || value > 255) {
            throw new AsmError(lineNo, value + " не байт");
        }
        return value & 0xFF;
    }

    private int evalWord(@NotNull final String expression, final int lineNo) {
        final int value = eval(expression, lineNo);
        if (value < -65536 || value > 0xFFFF) {
            throw new AsmError(lineNo, value + " не слово");
        }
        return value & 0xFFFF;
    }

    private int evalAddress(@NotNull final String expression, final int lineNo) {
        final int value = eval(expression, lineNo);
        if (value < 0 || value > 0xFFFF) {
            throw new AsmError(lineNo, "адрес " + String.format(HEX16_FMT, value & 0xFFFF) + " некорректен");
        }
        return value;
    }

    private int evalNonNegative(@NotNull final String expression, final int lineNo, @NotNull final String what) {
        final int value = eval(expression, lineNo);
        if (value < 0 || value > 0x10000) {
            throw new AsmError(lineNo, what + ": некорректный размер " + value);
        }
        return value;
    }

    //=-= Вывод =-=

    /** Записывает байты инструкции в образ (emit) или двигает счётчик. */
    private void write(@NotNull final Stmt stmt, @NotNull final List<Integer> bytes) {
        if (fEmit) {
            for (final int b : bytes) {
                fImage.put(fPc & 0xFFFF, b & 0xFF);
                fPc++;
            }
            addListing(fPc - bytes.size(), bytes, stmt);
        } else {
            fPc += bytes.size();
        }
    }

    /** Добавляет строку листинга. Адрес {@code -1} означает «адреса нет». */
    private void addListing(final int address, @Nullable final List<Integer> bytes, @NotNull final Stmt stmt) {
        String bytesText = "";
        if (bytes == null) {
            bytesText = "";
        } else {
            final StringBuilder sb = new StringBuilder();
            for (final int b : bytes) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(String.format("%02X", b & 0xFF));
            }
            bytesText = sb.toString();
        }
        if (bytes != null && bytes.size() > LISTING_BYTES) {
            final int cut = LISTING_BYTES * 3 - 1;
            fListing.add(formatListing(address, bytesText.substring(0, cut), stmt));
            for (int from = LISTING_BYTES; from < bytes.size(); from += LISTING_BYTES) {
                final int to = Math.min(from + LISTING_BYTES, bytes.size());
                final StringBuilder tail = new StringBuilder();
                for (int i = from; i < to; i++) {
                    if (tail.length() > 0) {
                        tail.append(' ');
                    }
                    tail.append(String.format("%02X", bytes.get(i) & 0xFF));
                }
                fListing.add(String.format("      %-23s %5d", tail, stmt.fLine));
            }
        } else {
            fListing.add(formatListing(address, bytesText, stmt));
        }
    }

    /** Строка листинга для резерва DS: вместо байтов — метка резерва. */
    private void addListingReserve(final int address, final int count, @NotNull final Stmt stmt) {
        fListing.add(formatListing(address, "(рез " + String.format(HEX16_FMT, count & 0xFFFF) + ')', stmt));
    }

    /** Выравнивает одну строку листинга; адрес {@code -1} — пустые четыре позиции. */
    @NotNull
    private static String formatListing(final int address, @NotNull final String bytesText,
                                        @NotNull final Stmt stmt) {
        final String addr = address < 0 ? "    " : String.format("%04X", address & 0xFFFF);
        return String.format("%s  %-23s %5d  %s", addr, bytesText, stmt.fLine, stmt.fText);
    }

    @NotNull
    private static String fmtHex(final int value) {
        return String.format(HEX16_FMT, value & 0xFFFF);
    }

    /** Результат трансляции. */
    public static final class Result {

        private final byte[] fImage;
        private final int fOrigin;
        private final Map<String, Integer> fSymbols;
        private final List<String> fListing;
        private final List<String> fErrors;

        Result(final byte[] image, final int origin, final Map<String, Integer> symbols,
               final List<String> listing, final List<String> errors) {
            fImage = image;
            fOrigin = origin;
            fSymbols = symbols;
            fListing = listing;
            fErrors = errors;
        }

        /**
         * Бинарный образ: непрерывный блок от {@link #getOrigin()} до конца.
         *
         * @return байты образа
         */
        public byte[] getImage() {
            return fImage;
        }

        /**
         * Адрес первого байта образа (минимальный использованный адрес).
         *
         * @return адрес начала образа
         */
        public int getOrigin() {
            return fOrigin;
        }

        /**
         * Таблица символов: имя — значение.
         *
         * @return карта символов (сортировка по имени)
         */
        public Map<String, Integer> getSymbols() {
            return fSymbols;
        }

        /**
         * Строки листинга (без заголовка с именем файла).
         *
         * @return строки листинга
         */
        public List<String> getListing() {
            return fListing;
        }

        /**
         * Список ошибок трансляции; пуст — трансляция успешна.
         *
         * @return сообщения об ошибках
         */
        public List<String> getErrors() {
            return fErrors;
        }

        /**
         * Успешность трансляции.
         *
         * @return true = ошибок нет, образ собран
         */
        public boolean isOk() {
            return fErrors.isEmpty();
        }
    }

    //=-= Символы и образ =-=

    /** Добавляет символ; повтор с другим значением в строгом проходе — ошибка. */
    private void define(@NotNull final String name, final int value, final int lineNo) {
        final Integer old = fSymbols.get(name);
        if (old != null && !fStrict && old != value) {
            // промежуточный раунд: значение ещё уточняется, перезапись допустима
            fSymbols.put(name, value);
            return;
        }
        if (old != null && old != value) {
            throw new AsmError(lineNo, "повтор имени " + name + ": " + fmtHex(old) + " и " + fmtHex(value));
        }
        fSymbols.put(name, value);
    }

    /** Собирает непрерывный бинарный образ, проверяя дыры вне резерва DS. */
    private byte[] buildBlob() {
        if (fImage.isEmpty()) {
            fErrors.add("образ не заполнялся");
            return new byte[0];
        }
        final int low = fImage.firstKey();
        final int high = fImage.lastKey();
        final byte[] blob = new byte[high - low + 1];

        // индекс зарезервированных диапазонов
        boolean[] reserved = new boolean[blob.length];
        for (final int[] range : fReserved) {
            final int from = Math.max(range[0], low);
            final int to = Math.min(range[0] + range[1] - 1, high);
            for (int a = from; a <= to; a++) {
                reserved[a - low] = true;
            }
        }

        // дыры: диапазоны адресов без байтов и вне DS-резерва
        final List<int[]> holes = new ArrayList<>();
        int holeStart = -1;
        for (int a = low; a <= high; a++) {
            if (!fImage.containsKey(a) && !reserved[a - low]) {
                if (holeStart < 0) {
                    holeStart = a;
                }
            } else if (holeStart >= 0) {
                holes.add(new int[]{holeStart, a - 1});
                holeStart = -1;
            }
        }
        if (holeStart >= 0) {
            holes.add(new int[]{holeStart, high});
        }
        if (!holes.isEmpty()) {
            final StringBuilder sb = new StringBuilder("дыры:");
            for (int i = 0; i < Math.min(holes.size(), 10); i++) {
                sb.append(' ').append(fmtHex(holes.get(i)[0]));
                if (holes.get(i)[1] != holes.get(i)[0]) {
                    sb.append('-').append(fmtHex(holes.get(i)[1]));
                }
            }
            if (holes.size() > 10) {
                sb.append(" ... всего ").append(holes.size());
            }
            fErrors.add(sb.toString());
        }

        for (final Map.Entry<Integer, Integer> entry : fImage.entrySet()) {
            blob[entry.getKey() - low] = entry.getValue().byteValue();
        }
        return blob;
    }

    /** Разобранная строка исходника. */
    private static final class Stmt {
        final int fLine;
        final String fText;
        final List<String> fArgs = new ArrayList<>();
        @Nullable String fLabel;
        @Nullable String fOpcode;

        Stmt(final int line, @Nullable final String text) {
            fLine = line;
            fText = text == null ? "" : text;
        }

        @NotNull
        String opcodeUpper() {
            return fOpcode == null ? "" : fOpcode.toUpperCase();
        }
    }

    private static final class UsageError extends RuntimeException {

        private static final long serialVersionUID = 1L;

        UsageError(final String message) {
            super(message);
        }
    }

    /** Результат разбора одной строки: метка, мнемоника, операнды, хвостовая запятая. */
    private static final class StatementParts {
        final List<String> fArgs = new ArrayList<>();
        @Nullable String fLabel;
        @Nullable String fOpcode;
        @Nullable String fOpcodeUpper;
        @Nullable String fContDirective;
    }

    /** Выражение: лексер и вычисление с приоритетами OR, XOR, AND, +- , умножение-деление-MOD, унарный минус. */
    private final class Expr {
        private final String fSrc;
        private final int fLine;
        private final int fHere;
        private final List<Object> fToks = new ArrayList<>();
        private int fPos;

        Expr(@NotNull final String src, final int lineNo, final int here) {
            fSrc = src;
            fLine = lineNo;
            fHere = here;
            tokenize();
        }

        int evaluate() {
            final int value = orLevel();
            if (fPos < fToks.size()) {
                throw error("мусор в конце выражения '" + fSrc + "'");
            }
            return value;
        }

        private AsmError error(final String text) {
            return new AsmError(fLine, text);
        }

        private void tokenize() {
            int i = 0;
            final int len = fSrc.length();
            while (i < len) {
                final char ch = fSrc.charAt(i);
                if (Character.isWhitespace(ch)) {
                    i++;
                    continue;
                }
                switch (ch) {
                    case '(':
                    case ')':
                    case '+':
                    case '-':
                    case '*':
                    case '/':
                        fToks.add(String.valueOf(ch));
                        i++;
                        continue;
                    case '$':
                        fToks.add(fHere);
                        i++;
                        continue;
                    case '\'':
                    case '\"':
                        i = tokenizeCharLiteral(i);
                        continue;
                    default:
                        // число или имя
                        final int start = i;
                        while (i < len && !Character.isWhitespace(fSrc.charAt(i)) &&
                                "+-*/()$'\"".indexOf(fSrc.charAt(i)) < 0) {
                            i++;
                        }
                        final String word = fSrc.substring(start, i);
                        fToks.add(parseAtom(word));
                }
            }
        }

        /** Считывает символьный литерал 'x' или "x": многосимвольный даёт
         * первый байт, пустой '' — ноль (правила TASM для операндов команд). */
        private int tokenizeCharLiteral(int i) {
            final char quote = fSrc.charAt(i);
            final StringBuilder content = new StringBuilder();
            i++;
            while (true) {
                if (i >= fSrc.length()) {
                    throw error("не закрыт символьный литерал в '" + fSrc + "'");
                }
                final char ch = fSrc.charAt(i);
                if (ch == quote) {
                    if (i + 1 < fSrc.length() && fSrc.charAt(i + 1) == quote) {
                        content.append(quote);
                        i += 2;
                    } else {
                        i++;
                        break;
                    }
                } else {
                    content.append(ch);
                    i++;
                }
            }
            final byte[] data = content.toString().getBytes(fCharset);
            // Правила TASM: многосимвольный литерал даёт первый байт, пустой '' — ноль
            fToks.add(data.length == 0 ? 0 : data[0] & 0xFF);
            return i;
        }

        /**
         * Число или идентификатор.
         *
         * <p>Формы чисел — как в TASM (docs/TASM, функция Digit): десятичная,
         * десятичная с суффиксом {@code D}/{@code d}, шестнадцатеричная
         * с обязательным суффиксом {@code h}/{@code H} и двоичная с суффиксом
         * {@code b}/{@code B} (только цифры 0/1). Суффикс {@code h} проверяется
         * первым, поэтому {@code 0BH} остаётся шестнадцатеричным числом.
         * Лексемы, начинающиеся с цифры, метками быть не могут — новые суффиксы
         * только расширяют приём (раньше такие слова давали «неизвестный символ»).</p>
         */
        @NotNull
        private Object parseAtom(@NotNull final String word) {
            if (word.isEmpty()) {
                throw error("пустая лексема в выражении '" + fSrc + "'");
            }
            final char last = word.charAt(word.length() - 1);
            if ((last == 'h' || last == 'H') && word.length() >= 2 && isHexDigits(word.substring(0, word.length() - 1))) {
                return Integer.parseInt(word.substring(0, word.length() - 1), 16);
            }
            if (last == 'b' || last == 'B') {
                final String digits = word.substring(0, word.length() - 1);
                if (isBinaryDigits(digits)) {
                    if (digits.length() > 31) {
                        throw error("двоичное число не помещается в 32 бита");
                    }
                    return Integer.parseInt(digits, 2);
                }
            }
            if ((last == 'd' || last == 'D') && isDecimalDigits(word.substring(0, word.length() - 1))) {
                return Integer.parseInt(word.substring(0, word.length() - 1), 10);
            }
            if (isDecimalDigits(word)) {
                return Integer.parseInt(word, 10);
            }
            final String upper = word.toUpperCase();
            if ("AND".equals(upper) || "OR".equals(upper) || "XOR".equals(upper) || "MOD".equals(upper)) {
                return upper;
            }
            final Integer symbol = fSymbols.get(word);
            if (symbol == null) {
                final Integer reserved = reservedAddress(word);
                if (reserved != null) {
                    return reserved;
                }
                if (fStrict) {
                    throw new AsmError(fLine, "неизвестный символ '" + word + "'", AsmError.KIND_UNKNOWN_SYMBOL);
                }
                return 0;
            }
            return symbol;
        }

        /**
         * Зарезервированные сокращения встроенных ассемблеров RAMFOS:
         * {@code C<xx>} — подпрограммы монитора (0C800h + xxh),
         * {@code T<xx>} — функции ОС RAM-диска (0F800h + xxh);
         * xx — ровно две шестнадцатеричные цифры (как принято в RAMFOS).
         * Действуют, только если такое имя не определено меткой/EQU.
         */
        @Nullable
        private Integer reservedAddress(@NotNull final String word) {
            if (word.length() != 3 || (word.charAt(0) != 'C' && word.charAt(0) != 'T')) {
                return null;
            }
            final String digits = word.substring(1);
            if (!isHexDigits(digits)) {
                return null;
            }
            final int base = word.charAt(0) == 'C' ? 0xC800 : 0xF800;
            return base + Integer.parseInt(digits, 16);
        }

        private boolean isHexDigits(@NotNull final String s) {
            if (s.isEmpty()) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                final char ch = s.charAt(i);
                if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F'))) {
                    return false;
                }
            }
            return true;
        }

        private boolean isDecimalDigits(@NotNull final String s) {
            if (s.isEmpty()) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                final char ch = s.charAt(i);
                if (ch < '0' || ch > '9') {
                    return false;
                }
            }
            return true;
        }

        private boolean isBinaryDigits(@NotNull final String s) {
            if (s.isEmpty()) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                final char ch = s.charAt(i);
                if (ch != '0' && ch != '1') {
                    return false;
                }
            }
            return true;
        }

        private boolean isOperator(@NotNull final Object token, @NotNull final String op) {
            return token instanceof String && token.equals(op);
        }

        private int orLevel() {
            int value = xorLevel();
            while (fPos < fToks.size() && isOperator(fToks.get(fPos), "OR")) {
                fPos++;
                value |= xorLevel();
            }
            return value;
        }

        private int xorLevel() {
            int value = andLevel();
            while (fPos < fToks.size() && isOperator(fToks.get(fPos), "XOR")) {
                fPos++;
                value ^= andLevel();
            }
            return value;
        }

        private int andLevel() {
            int value = addLevel();
            while (fPos < fToks.size() && isOperator(fToks.get(fPos), "AND")) {
                fPos++;
                value &= addLevel();
            }
            return value;
        }

        private int addLevel() {
            int value = mulLevel();
            while (fPos < fToks.size()) {
                final Object token = fToks.get(fPos);
                if (isOperator(token, "+")) {
                    fPos++;
                    value += mulLevel();
                } else if (isOperator(token, "-")) {
                    fPos++;
                    value -= mulLevel();
                } else {
                    break;
                }
            }
            return value;
        }

        private int mulLevel() {
            int value = unary();
            while (fPos < fToks.size()) {
                final Object token = fToks.get(fPos);
                if (isOperator(token, "*")) {
                    fPos++;
                    value *= unary();
                } else if (isOperator(token, "/")) {
                    fPos++;
                    value /= unary();
                } else if (isOperator(token, "MOD")) {
                    fPos++;
                    value %= unary();
                } else {
                    break;
                }
            }
            return value;
        }

        private int unary() {
            if (fPos < fToks.size() && isOperator(fToks.get(fPos), "-")) {
                fPos++;
                return -unary();
            }
            return primary();
        }

        private int primary() {
            if (fPos >= fToks.size()) {
                throw error("обрыв выражения '" + fSrc + "'");
            }
            final Object token = fToks.get(fPos);
            fPos++;
            if (token instanceof Integer) {
                return (Integer) token;
            }
            if (isOperator(token, "(")) {
                final int value = orLevel();
                if (fPos >= fToks.size() || !isOperator(fToks.get(fPos), ")")) {
                    throw error("нет ')' в '" + fSrc + "'");
                }
                fPos++;
                return value;
            }
            throw error("неожиданная лексема в '" + fSrc + "'");
        }
    }
}
