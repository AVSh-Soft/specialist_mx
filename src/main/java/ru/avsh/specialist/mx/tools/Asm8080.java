package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Двухпроходный ассемблер процессора Intel 8080A (КР580ВМ80А): консольный
 * инструмент трансляции исходников (BIOS CP/M, RAMFOS, загрузчики) в образ.
 *
 * <pre>
 * java -cp specialist_mx.jar ru.avsh.specialist.mx.tools.Asm8080 файл.asm \
 *      --enc koi8-r -o файл.bin --lst файл.lst
 * </pre>
 *
 * <p>Кодировка по умолчанию — KOI8-R; {@code --enc} принимает любое имя
 * из {@code java.nio.charset}. Автоподмены нет: файл в UTF-8 при
 * однобайтовой кодировке отвергается с подсказкой.</p>
 *
 * <p>Синтаксис, формы чисел, сокращения RAMFOS и правила сборки образа —
 * {@code docs/asm8080.md} в репозитории.</p>
 *
 * @author AVSh
 */
public final class Asm8080 {

    /** Максимум раундов разрешения зависимостей EQU/DS. */
    private static final int    MAX_ROUNDS    = 32;
    /** Наибольшее число байтов в одной строке листинга. */
    private static final int    LISTING_BYTES =  8;
    /** Формат печати 16-битного числа: четыре hex-цифры с суффиксом «h». */
    private static final String HEX16_FMT     = "%04Xh";

    /**
     * Кодировка исходников по умолчанию: KOI8-R — историческая для «Специалиста»
     * и для принятых исходников SGcpm1.4. Другие (CP1251, UTF-8) задаются
     * ключом {@code --enc}.
     */
    public static final Charset KOI8_R = Charset.forName("KOI8-R");

    /** Кэш признака «кодировка однобайтовая»: проверка полного диапазона байтов недешёвая. */
    private static final Map<String, Boolean> SINGLE_BYTE_CACHE = new ConcurrentHashMap<>();

    // -= Поля =-
    private final                   Charset fCharset;
    private final                List<Stmt> fStmts  ;
    private final     Map<String , Integer> fSymbols   = new TreeMap      <>();
    private final TreeMap<Integer, Integer> fImage     = new TreeMap      <>();
    /** Зарезервированные DS-диапазоны: {начало, длина}. */
    private final               List<int[]> fReserved  = new ArrayList    <>();
    /** Имена, объявленные через EQU: на них ссылки вперёд законны. */
    private final              Set <String> fEquLabels = new LinkedHashSet<>();
    private final              List<String> fListing   = new ArrayList    <>();
    private final     LinkedHashSet<String> fErrors    = new LinkedHashSet<>();

    /** Последнее выражение опиралось на неизвестное имя (ему подставлен ноль). */
    private boolean fUnresolved ;
    /** Начало образа: минимальный адрес участка, в том числе резерва DS. */
    private int     fOrigin = -1;
    /** Число адресов, записанных повторно за текущий проход (выводится в строке OK). */
    private int     fOverwritten;

    private int     fPc    ;
    private boolean fStrict;
    private boolean fEmit  ;

    private Asm8080(final @NotNull Charset charset, final @NotNull List<Stmt> stmts) {
        fCharset = charset;
        fStmts   = stmts  ;
    }

    /**
     * Транслирует исходник.
     *
     * @param source  текст исходника
     * @param charset кодировка исходника и строковых литералов
     * @return результат трансляции (образ валиден только при отсутствии ошибок)
     */
    @NotNull
    public static Result assemble(final @NotNull String source, final @NotNull Charset charset) {
        final String  clean = source.startsWith("\uFEFF") ? source.substring(1) : source;
        final Asm8080 asm   = new Asm8080(charset, parse(clean));

        String signature = asm.signature();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            // Ошибки промежуточного раунда не итоговые: символы ещё сходятся, и
            // легальная ссылка вперёд в EQU давала здесь вечный ложный отказ.
            // Настоящий цикл не пропадёт — строгие проходы сообщат его сами.
            asm.fErrors.clear();
            asm.runPass(false, false);
            if (signature.equals(asm.signature())) {
                break;
            }
            signature = asm.signature();
        }
        if (!signature.equals(asm.signature())) {
            asm.fErrors.add("зависимости EQU/DS не сходятся за " + MAX_ROUNDS + " проходов;"
                          + " проверьте, нет ли цикла EQU: "     + asm.unsettledEqu());
        }

        asm.runPass(true, false);
        asm.runPass(true, true );

        final byte[] image = asm.buildBlob();
        return new Result(
                          image,
                         (image.length == 0) ? 0 : asm.fOrigin,
                          new TreeMap  <>(asm.fSymbols),
                          new ArrayList<>(asm.fListing),
                          new ArrayList<>(asm.fErrors),
                          asm.fOverwritten);
    }

    /**
     * Консольный запуск.
     *
     * <pre>Asm8080 источник [--enc имя] [-o файл.bin] [--lst файл.lst]</pre>
     *
     * @param args параметры командной строки
     */
    public static void main(final @NotNull String[] args) {
        try {
            runMain(args);
        } catch (final UsageError e) {
            System.err.println(toLatin(e.getMessage()));
            System.exit(2);
        } catch (final IOException e) {
            System.err.println(toLatin("ошибка ввода-вывода: " + e.getMessage()));
            System.exit(2);
        }
    }

    // -= API =-

    private static void runMain(final @NotNull String[] args) throws IOException {
        String srcPath = null;
        String outPath = null;
        String lstPath = null;
        String encName = KOI8_R.name();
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

        final Path   path   = Paths.get(srcPath);
        final Result result = assemble(readSource(Files.readAllBytes(path), charset, srcPath), charset);

        if (!result.isOk()) {
            for (final String error : result.getErrors()) {
                System.err.println(toLatin(error));
            }
            System.err.println("FAIL: " + result.getErrors().size() + " error(s)");
            System.exit(1);
        }

        if (outPath == null) {
            final String name    = path.getFileName().toString();
            final int    dot     = name.lastIndexOf('.');
                         outPath = (dot > 0 ? name.substring(0, dot) : name) + ".bin";
        }
        final Path out = outputPath(path, outPath);
        Files.write(out, result.getImage());
        System.out.println("OK origin=" + fmtHex(result.getOrigin())
                + " size=" + result.getImage().length
                + " end=" + fmtHex(result.getOrigin() + result.getImage().length - 1)
                + " symbols=" + result.getSymbols().size()
                + " overwritten=" + result.getOverwritten() + " -> " + out);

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
    private static Path outputPath(final @NotNull Path source, final @NotNull String name) {
        final Path path = Paths.get(name);
        if ((name.indexOf('/') >= 0) || (name.indexOf('\\') >= 0) || path.isAbsolute()) {
            return path;
        }
        return source.resolveSibling(name);
    }

    /**
     * Декодирует байты исходника указанной кодировкой; автоподстановки нет.
     *
     * <p>Отказ — вместо испорченного образа — в двух случаях: байты не
     * читаются этой кодировкой, либо файл явно записан в UTF-8, а указана
     * однобайтовая (её чтение прошло бы молча и дало мусор).</p>
     *
     * @param data    байты файла
     * @param charset кодировка исходника
     * @param name    имя файла для сообщения
     * @return текст исходника без маркера порядка байтов
     * @throws UsageError если байты не читаются этой кодировкой или записаны
     *                    в UTF-8 при однобайтовой указанной
     */
    @NotNull
    public static String readSource(final byte @NotNull [] data,
                                    final Charset charset      ,
                                    final @NotNull String name ) {

        final CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput     (CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        final String source;
        try {
            source = decoder.decode(ByteBuffer.wrap(data)).toString();
        } catch (final CharacterCodingException e) {
            throw new UsageError(describeBadEncoding(e, data, charset, name));
        }
        final Charset foreign = foreignCharset(data, charset);
        if (foreign != null) {
            throw new UsageError(describeForeignCharset(data, charset, foreign, name));
        }
        return source.startsWith("\uFEFF") ? source.substring(1) : source;
    }

    /**
     * Объясняет, что файл записан в другой кодировке: где первый «неродной»
     * байт и какой ключ {@code --enc} поставить.
     *
     * @param data    байты файла
     * @param charset кодировка, указанная пользователем
     * @param foreign кодировка, в которой файл на самом деле
     * @param name    имя файла
     * @return текст отказа
     */
    @NotNull
    private static String describeForeignCharset(final byte @NotNull [] data   ,
                                                 final @NotNull Charset charset,
                                                 final @NotNull Charset foreign,
                                                 final @NotNull String name    ) {

        return name + ": файл не в " + charset.name() + ", а в " + foreign.name()
                    + " (строка " + foreignLine(data) + ") - укажите --enc "
                    + foreign.name().toLowerCase(Locale.ROOT);
    }

    /**
     * Кодировка, в которой файл явно записан вместо указанной: только UTF-8
     * (разбирается целиком и содержит многобайтовую последовательность).
     * Пустой результат означает «файл в указанной кодировке».
     *
     * @return {@link StandardCharsets#UTF_8} или {@code null}
     */
    @Nullable
    private static Charset foreignCharset(final byte @NotNull [] data   ,
                                          final @NotNull Charset charset) {

        if (!isSingleByte(charset) || charset.equals(StandardCharsets.UTF_8)) {
            return null;
        }
        if (!hasHighBytes(data) || !hasMultiByte(data) || !decodesStrictly(data, StandardCharsets.UTF_8)) {
            return null;
        }
        return StandardCharsets.UTF_8;
    }

    /**
     * Признак однобайтовой кодировки: почти все 256 байтов уже образуют
     * символы (в CP1251 не отображён лишь 98h, у UTF-8 — половина).
     */
    private static boolean isSingleByte(final @NotNull Charset charset) {
        final Boolean cached = SINGLE_BYTE_CACHE.get(charset.name());
        if (cached != null) {
            return cached;
        }
        int unmapped   = 0;
        for (int value = 0; value < 0x100; value++) {
            if (!decodesStrictly(new byte[]{(byte) value}, charset)) {
                unmapped++;
            }
        }
        final boolean singleByte = unmapped <= 1;
        SINGLE_BYTE_CACHE.put(charset.name(), singleByte);
        return singleByte;
    }

    /** Есть ли байты старше 7Fh (текст не чистый ASCII). */
    private static boolean hasHighBytes(final byte @NotNull [] data) {
        for (final byte b : data) {
            if ((b & 0x80) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Разбирается ли файл целиком указанной кодировкой. */
    private static boolean decodesStrictly(final byte @NotNull [] data, final @NotNull Charset charset) {
        try {
            charset.newDecoder()
                    .onMalformedInput      (CodingErrorAction.REPORT)
                    .onUnmappableCharacter (CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data));
            return true;
        } catch (final CharacterCodingException e) {
            return false;
        }
    }

    /** Есть ли в файле многобайтовая последовательность UTF-8 (байт-лидер 110x … 1111011x). */
    private static boolean hasMultiByte(final byte @NotNull [] data) {
        for (final byte b : data) {
             final int value = b & 0xFF;
             if ((value >= 0xC0) && (value <= 0xF7)) {
                return true;
             }
        }
        return false;
    }

    /** Строка первого байта старше 7Fh — для подсказки о чужой кодировке. */
    private static int foreignLine(final byte @NotNull [] data) {
        for (int i = 0; i < data.length; i++) {
            if ((data[i] & 0x80) != 0) {
                return lineOf(data, i);
            }
        }
        return 1;
    }

    /**
     * Объясняет отказ декодирования: кодировка, вид сбоя и строка. Подсказку
     * про чужую кодировку даёт отдельная ветка {@link #foreignCharset} —
     * здесь файл в указанной кодировке просто не читается.
     */
    @NotNull
    private static String describeBadEncoding(final @NotNull CharacterCodingException error,
                                              final byte @NotNull [] data   ,
                                              final @NotNull Charset charset,
                                              final @NotNull String  name   ) {

        final StringBuilder message = new StringBuilder();
        message.append(name)
               .append(": байты не читаются как ")
               .append(charset.name());
        int position = -1;
        if (error instanceof MalformedInputException) {
            position = firstBadOffset(data, charset);
            message.append(" (недопустимая последовательность байтов)");
        } else if (error instanceof UnmappableCharacterException) {
            message.append(" (символ не представим этой кодировкой)");
        }
        if (position >= 0) {
            message.append(" в строке ").append(lineOf(data, position));
        }
        return message.toString();
    }

    /**
     * Смещение первого байта, на котором строгая декодировка ломается.
     *
     * <p>Обрезанная последовательность в самом конце файла даёт
     * {@code UNDERFLOW}, а не ошибку: без флага «конец ввода» позиция сбоя
     * у такой последовательности не находится.</p>
     *
     * @return смещение или -1, если смещение не определить
     */
    private static int firstBadOffset(final byte @NotNull [] data, final @NotNull Charset charset) {
        final CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput     (CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        final ByteBuffer buffer   = ByteBuffer.wrap(data );
        final CoderResult outcome = decoder.decode (buffer, CharBuffer.allocate(data.length + 1), true);
        return outcome.isError()  ? buffer.position() : -1;
    }

    /** Строка файла (с единицы) по смещению байта — для сообщения об отказе чтения. */
    private static int lineOf(final byte @NotNull [] data, final int offset) {
        int  line  = 1;
        for (int i = 0; (i < offset) && (i < data.length); i++) {
            if (data[i] == '\n') {
                line++;
            }
        }
        return line;
    }

    /** Переводит кириллические сообщения диагностики в латиницу для консоли. */
    @NotNull
    private static String toLatin(final @NotNull String message) {
        return message
                .replace("строка в операнде", "string in operand")
                .replace("строка в DW", "string in DW")
                .replace("испорченная строка", "malformed string")
                .replace("строка", "line")
                .replace("неизвестный символ", "unknown symbol")
                .replace("повтор имени", "duplicate symbol")
                .replace("повторное объявление EQU", "duplicate EQU")
                .replace("плохое имя", "bad symbol name")
                .replace("неизвестная команда", "unknown mnemonic")
                .replace("неподдержанная форма команды", "unsupported operand form")
                .replace("не закрыт символьный литерал", "unterminated character literal")
                .replace("не байт", "not a byte")
                .replace("не слово", "not a 16-bit word")
                .replace("двоичное число не помещается в 32 бита", "binary number too long")
                .replace("число не помещается в 32 бита", "number does not fit in 32 bits")
                .replace("адрес", "address")
                .replace("некорректен", "out of range")
                .replace("некорректный размер", "bad size")
                .replace("пустой элемент списка", "empty item of list")
                .replace("висячая запятая без продолжения списка", "dangling comma with no continuation")
                .replace("нет операндов", "no operands")
                .replace("лишние операнды", "extra operands")
                .replace("ждал", "expected")
                .replace("операндов", "operands")
                .replace("требует", "requires")
                .replace("зарезервированное имя", "reserved name")
                .replace("пустая метка", "empty label")
                .replace("пустая лексема", "empty token")
                .replace("мусор в конце выражения", "trailing garbage")
                .replace("неожиданная лексема", "unexpected token")
                .replace("обрыв выражения", "incomplete expression")
                .replace("нет ')' в", "missing ')' in")
                .replace("деление на ноль", "division by zero")
                .replace("переполнение при делении", "division overflow")
                .replace("выходит за 64 КБ", "overflows 64 KB")
                .replace("не регистровая пара", "not a register pair")
                .replace("не регистр", "not a register")
                .replace("не пара PUSH/POP", "not a PUSH/POP pair")
                .replace("ожидалась пара B или D", "expected B or D pair")
                .replace("ссылается на ещё не определённое имя", "refers to an undefined name")
                .replace("цикл или неразрешимая ссылка в EQU", "EQU cycle or unresolved reference")
                .replace("(цикл?)", "(cycle?)")
                .replace("не сходится", "does not settle")
                .replace("MOV M,M запрещён (это код HLT)", "MOV M,M is illegal (it is HLT)")
                .replace("RST: номер вне 0..7", "RST index out of 0..7")
                .replace("DS: некорректный размер", "DS: bad size")
                .replace("дыра", "hole")
                .replace("образ пуст", "image is empty")
                .replace("образ не заполнялся", "nothing was generated")
                .replace("зависимости EQU/DS не сходятся", "EQU/DS dependencies do not settle")
                .replace("проверьте, нет ли цикла EQU", "check for an EQU cycle")
                .replace("байты не читаются как", "bytes cannot be decoded as")
                .replace("недопустимая последовательность байтов", "malformed byte sequence")
                .replace("символ не представим этой кодировкой", "character is not representable in this charset")
                .replace("файл не в", "file is not in")
                .replace(", а в ", ", but in ")
                .replace("укажите --enc", "specify --enc")
                .replace("кодировка '", "unknown encoding '")
                .replace("' неизвестна", "'")
                .replace("ошибка ввода-вывода", "I/O error");
    }

    /** Разбирает текст исходника в список statements (до END включительно). */
    @NotNull
    private static List<Stmt> parse(final @NotNull String source) {
        final String[] rawLines = source.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        final List<Stmt> result = new ArrayList<>();
           String contDirective = null;
        for (int i = 0; i < rawLines.length; i++) {
            String line = rawLines[i];
            if (contDirective != null) {
                if (stripComment(line).trim().isEmpty()) {
                    // Продолжение обещано, а следующая строка пуста: список не
                    // продолжился. Ошибка падает на строку с запятой, пустую
                    // строку разбираем как обычную пустую.
                    result.get(result.size() - 1).fParseError =
                            new AsmError(i, "висячая запятая без продолжения списка");
                    contDirective = null;
                    continue;
                }
                line = applyContinuation(line, contDirective);
                contDirective = null;
            }
            final String      stripped = stripComment(line).trim();
            // Поле метки - начало строки. Без этого признака разбор не способен
            // отличить метку без двоеточия от мнемоники, и любое неизвестное слово
            // с отступом становилось меткой: команда исчезала молча.
            final boolean    labelField = !startsWithBlank(line);
            final Stmt stmt = new Stmt(i + 1, stripped);
            try {
                final StatementParts parts = statement(stripped, i + 1, labelField);
                stmt.fLabel  = parts.fLabel ;
                stmt.fOpcode = parts.fOpcode;
                stmt.fArgs.addAll(parts.fArgs);
                if ("END".equals(parts.fOpcodeUpper)) {
                    result.add(stmt);
                    break;
                }
                if (parts.fContDirective != null) {
                    contDirective = parts.fContDirective;
                }
            } catch (final AsmError e) {
                // Разбор идёт до пассов: без перехвата ошибка поля метки ушла бы
                // из main исключением мимо общего списка ошибок и строки FAIL.
                stmt.fParseError = e;
            }
            result.add(stmt);
        }
        if (contDirective != null) {
            // То же обещание продолжения без новой строки (файл кончился).
            result.get(result.size() - 1).fParseError =
                    new AsmError(result.get(result.size() - 1).fLine,
                                 "висячая запятая без продолжения списка");
        }
        return result;
    }

    /** Пустая ли строка или начинающаяся с пробела либо табуляции (то есть не из поля метки). */
    private static boolean startsWithBlank(final @NotNull String line) {
        // Продолжение списка DB/DW после висячей запятой снабжается отступом
        // намеренно: оно относится к предыдущей директиве и меткой быть не может.
        return line.isEmpty() || Character.isWhitespace(line.charAt(0));
    }

    /** Обрезает комментарий с учётом строковых литералов. */
    @NotNull
    private static String stripComment(final @NotNull String line) {
        final StringBuilder out = new StringBuilder(line.length());
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            final char ch = line.charAt(i);
            if (quote != 0) {
                out.append(ch);
                if (ch == quote) {
                    if (((i + 1) < line.length()) && (line.charAt(i + 1) == quote)) {
                        out.append(quote);
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (ch == ';') {
                break;
            } else {
                if ((ch == '\'') || (ch == '\"')) {
                    quote = ch;
                }
                out.append(ch);
            }
        }
        return out.toString();
    }

    /** Собирает строку-продолжение списка DB/DW после висячей запятой. */
    @NotNull
    private static String applyContinuation(final @NotNull String line, final @NotNull String directive) {
        String body = line.trim();
        if (body.regionMatches(true, 0, directive, 0, directive.length())) {
            body = body.substring(directive.length()).trim();
        }
        return "    " + directive + ' ' + body;
    }

    //=-= Разбор =-=

    /**
     * Разбирает очищенную строку на метку, мнемонику и операнды.
     *
     * @param labelField true, если содержательная часть строки начинается с её начала -
     *                   только тогда одиночное имя без двоеточия читается меткой. Иначе
     *                   оно остаётся мнемоникой, и неизвестная мнемоника становится
     *                   ошибкой, а не молча исчезнувшей командой.
     */
    @NotNull
    private static StatementParts statement(final @NotNull String line, final int lineNo,
                                           final boolean labelField) {
        final StatementParts parts = new StatementParts();
        final   List<String> words = splitWords(line);
        if (words.isEmpty()) {
            return parts;
        }

        // Метка: NAME: слитно, NAME: отдельно или NAME в первой колонке
        String first = words.get(0);
        if (first.endsWith(":") && (first.length() > 1)) {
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
            } else if (labelField && !isKeyword(first) && looksLikeName(first)) {
                parts.fLabel = first;
                checkName(parts.fLabel, lineNo);
                words.remove(0);
            }
        }

        if (words.isEmpty()) {
            return parts;
        }

        parts.fOpcode      = words.get(0);
        parts.fOpcodeUpper = parts.fOpcode.toUpperCase();
        words.remove(0);

        // Операнды: слова между запятыми (запятая всегда отдельным словом);
        // пробелы внутри операнда восстанавливаются, запятые — нет.
        final String opcodeUpper = parts.fOpcodeUpper;
        final  List<String> args = parts.fArgs;
        StringBuilder current = null;
        boolean sawComma = false;
        for (final String word : words) {
            if (word.equals(",")) {
                if (current != null) {
                    args.add(current.toString());
                    current = null;
                } else {
                    // Запятая без элемента перед ней (начало списка или две
                    // подряд): пустой элемент дойдёт до DB/DW и даст ошибку.
                    // Раньше он выбрасывался здесь молча, сдвигая данные.
                    args.add("");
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
    private static String contDirectiveOf(final @Nullable String opcodeUpper) {
        if ("DB".equals(opcodeUpper) || "DEFB".equals(opcodeUpper)) {
            return "DB";
        }
        if ("DW".equals(opcodeUpper) || "DEFW".equals(opcodeUpper)) {
            return "DW";
        }
        return null;
    }

    /** Похожа ли лексема на имя (для меток без двоеточия). */
    private static boolean looksLikeName(final @NotNull String word) {
        final char head = word.charAt(0);
        if (!Character.isLetter(head) && (head != '_')) {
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
    private static boolean isKeyword(final @NotNull String word) {
        final String upper = word.toUpperCase();
        switch (upper) {
            case "ORG": case "END" : case "EQU": case "DB"  : case "DEFB":
            case "DW" : case "DEFW": case "DS" : case "DEFS":
                return true;
            default:
                return AsmOpTable.isReservedWord(word);
        }
    }

    /** Режет строку на слова по пробелам и запятым вне строковых литералов. */
    @NotNull
    private static List<String> splitWords(final @NotNull String line) {
        final List<String> words = new ArrayList <> ();
        final StringBuilder  cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            final char ch = line.charAt(i);
            if (quote != 0) {
                cur.append(ch);
                if (ch == quote) {
                    if (((i + 1) < line.length()) && (line.charAt(i + 1) == quote)) {
                        cur.append(quote);
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if ((ch == '\'') || (ch == '\"')) {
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

    private static void flush(final @NotNull List<String> words, final @NotNull StringBuilder cur) {
        if (cur.length() > 0) {
            words.add(cur.toString());
            cur.setLength(0);
        }
    }

    private static void checkName(final @NotNull String name, final int lineNo) {
        if (name.isEmpty()) {
            throw new AsmError(lineNo, "пустая метка");
        }
        if (!looksLikeName(name)) {
            throw new AsmError(lineNo, "плохое имя '" + name + "'");
        }
        final String upper = name.toUpperCase();
        switch (upper) {
            case "ORG": case "END" : case "EQU": case "DB"  : case "DEFB":
            case "DW" : case "DEFW": case "DS" : case "DEFS":
            case "AND": case "OR"  : case "XOR": case "MOD" :
                throw new AsmError(lineNo, "зарезервированное имя '" + name + "'");
            default:
                if (AsmOpTable.isReservedWord(name)) {
                    throw new AsmError(lineNo, "зарезервированное имя '" + name + "'");
                }
        }
    }

    private static void putWord(final @NotNull List<Integer> bytes, final int value) {
        bytes.add( value & 0xFF);
        bytes.add((value >> 8) & 0xFF);
    }

    /** Разбирает строковый литерал: снимает ограничители, разворачивает удвоение. */
    @NotNull
    private String unquote(final @NotNull String token, final int lineNo) {
        final char quote = token.charAt(0);
        if ((token.length() < 2) || (token.charAt(token.length() - 1) != quote)) {
            throw new AsmError(lineNo, "испорченная строка " + token);
        }
        final StringBuilder out = new StringBuilder();
        for (int i = 1; i < token.length() - 1; i++) {
            final char ch = token.charAt(i);
            out.append(ch);
            if ((ch == quote) && ((i + 1) < (token.length() - 1)) && (token.charAt(i + 1) == quote)) {
                i++;
            }
        }
        return out.toString();
    }

    // -= Пассы =-

    /** Отпечаток состояния для проверки стабилизации между раундами. */
    @NotNull
    private String signature() {
        return fSymbols.toString();
    }

    /** Имена EQU, чьи значения так и не сошлись (признак цикла). */
    @NotNull
    private String unsettledEqu() {
        return fEquLabels.isEmpty() ? "(EQU нет)" : String.join(", ", fEquLabels);
    }

    private void requireArgs(final @NotNull Stmt stmt, final int count) {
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
           fPc  =      0;
        fOrigin =     -1;
          fEmit =   emit;
        fStrict = strict;

            fImage.clear();
         fReserved.clear();
        fEquLabels.clear();
     fOverwritten = 0;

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
    private boolean visit(final @NotNull Stmt stmt) {
        if (stmt.fParseError != null) {
            throw stmt.fParseError;
        }
        if (stmt.fLabel != null) {
            if ("EQU".equals(stmt.opcodeUpper())) {
                defineEqu(stmt.fLabel, stmt);
                addListing(-1, stmt);
                return false;
            }
            define(stmt.fLabel, fPc, stmt.fLine);
        }

        final String opc = stmt.opcodeUpper();
        if (opc.isEmpty()) {
            addListing(-1, stmt);
            return false;
        }

        switch (opc) {
            case "END":
                addListing(-1, stmt);
                return true;

            case "ORG":
                requireArgs(stmt, 1);
                fPc = evalAddress(stmt.fArgs.get(0), stmt.fLine);
                addListing(fPc, stmt);
                return false;

            case "EQU":
                throw new AsmError(stmt.fLine, "EQU требует ИМЯ: и значение");

            case "DS"  :
            case "DEFS":
                doDs(stmt);
                return false;

            case "DB"  :
            case "DEFB":
                doDb(stmt);
                return false;

            case "DW"  :
            case "DEFW":
                doDw(stmt);
                return false;

            default:
                doInstruction(stmt);
                return false;
        }
    }

    /** Разрешает EQU от метки строки; метка задаётся параметром — вызывающий код уже проверил её непустоту. */
    private void defineEqu(final @NotNull String label, final @NotNull Stmt stmt) {
        requireArgs(stmt, 1);
        if (fStrict) {
            // EQU одно на имя: повтор объявления — ошибка исходника, а не уточнение
            if (fEquLabels.contains(label)) {
                throw new AsmError(stmt.fLine, "повторное объявление EQU " + label);
            }
            fEquLabels.add(label);
        }
        final int value = eval(stmt.fArgs.get(0), stmt.fLine);
        if (fEquLabels.contains(label)) {
            // Значение EQU уже известно с прошлого раунда: оно обязано совпасть.
            final   Integer  known =    fSymbols.get(label);
            final int old = (known == null) ? value : known;
            if (old != value) {
                throw new AsmError(stmt.fLine, "EQU " + label + " не сходится: было "
                        + fmtHex(old) + ", стало " + fmtHex(value) + " (цикл?)");
            }
        } else if (fUnresolved) {
            // Неизвестное имя подставлено нулём: первое объявление EQU не должно
            // опираться на символ, которого до него ещё нет в проходе.
            throw new AsmError(stmt.fLine, "EQU " + label + " ссылается на ещё не определённое имя (цикл?)");
        }
        define(label, value, stmt.fLine);
        fEquLabels.add(label);
    }

    private void doDs(final @NotNull Stmt stmt) {
        requireArgs(stmt, 1);
        final int count = evalNonNegative(stmt.fArgs.get(0), stmt.fLine, "DS");
        final int start = fPc;
        advance(fPc, count, stmt.fLine);
        if (count > 0) {
            fReserved.add(new int[]{start, count});
            if (fOrigin > start || fOrigin < 0) {
                fOrigin = start;
            }
        }
        if (fEmit) {
            addListingReserve(start, count, stmt);
        }
    }

    /**
     * Сдвигает счётчик адреса, не давая ему завернуться за 64 КБ:
     * иначе {@code DS} на краю памяти молча «перепрыгнул» бы в начало и
     * остался бы в образе неучтённым.
     */
    private void advance(final int from, final int count, final int lineNo) {
        if (from + count > 0x10000) {
            throw new AsmError(lineNo, "адрес " + fmtHex(from + count)
                    + " выходит за 64 КБ (начало " + fmtHex(from) + ", байтов " + count + ")");
        }
        fPc = from + count;
    }

    private void doDb(final @NotNull Stmt stmt) {
        // Без проверки строка без операндов исчезала молча: ни байтов, ни листинга.
        if (stmt.fArgs.isEmpty()) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": нет операндов");
        }
        final List<Integer> bytes = new ArrayList<>();
        for (final String raw : stmt.fArgs) {
            if (raw.isEmpty()) {
                throw new AsmError(stmt.fLine, "пустой элемент списка DB");
            }
            appendDbItem(raw, stmt.fLine, bytes);
        }
        write(stmt, bytes);
    }

    private void doDw(final @NotNull Stmt stmt) {
        // Без проверки строка без операндов исчезала молча: ни байтов, ни листинга.
        if (stmt.fArgs.isEmpty()) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": нет операндов");
        }
        final List<Integer> bytes = new ArrayList<>();
        for (final String raw : stmt.fArgs) {
            if (raw.isEmpty()) {
                throw new AsmError(stmt.fLine, "пустой элемент списка DW");
            }
            if ((raw.charAt(0) == '\'') || (raw.charAt(0) == '\"')) {
                throw new AsmError(stmt.fLine, "строка в DW");
            }
            putWord(bytes, evalWord(raw, stmt.fLine));
        }
        write(stmt, bytes);
    }

    /**
     * Добавляет элемент DB (строку или выражение).
     *
     * <p>Элемент, начинающийся с кавычки, считается строкой, только когда
     * закрывающая кавычка стоит в конце элемента (хвост из пробелов не в
     * счёт; удвоение {@code ''} внутри строку не заканчивает). Если после
     * закрывающей кавычки есть продолжение ({@code DB 'A'+80h} — штатная
     * форма диалекта Zilog), элемент вычисляется как выражение: символьный
     * литерал даёт свой код, многосимвольная строка — первый байт.</p>
     */
    private void appendDbItem(final @NotNull String raw, final int lineNo, final @NotNull List<Integer> bytes) {
        final char head = raw.charAt(0);
        if (((head == '\'') || (head == '\"')) && isWholeString(raw)) {
            final byte[] data = unquote(raw, lineNo).getBytes(fCharset);
            for (final byte b : data) {
                bytes.add(b & 0xFF);
            }
        } else {
            bytes.add(evalByte(raw, lineNo));
        }
    }

    /** true, если элемент целиком является строковым литералом: первая
     * кавычка парная, закрывающая — последний значащий символ. */
    private static boolean isWholeString(final @NotNull String token) {
        final char quote = token.charAt(0);
        int i = 1;
        while (i < token.length()) {
            if (token.charAt(i) != quote) {
                i++;
                continue;
            }
            if (((i + 1) < token.length()) && (token.charAt(i + 1) == quote)) {
                i += 2;
                continue;
            }
            return token.substring(i + 1).trim().isEmpty();
        }
        return false;
    }

    //=-= Команды =-=

    private void doInstruction(final @NotNull Stmt stmt) {
        final AsmOpTable.Op op = AsmOpTable.get(stmt.fOpcode);
        if (op == null) {
            throw new AsmError(stmt.fLine, "неизвестная команда '" + stmt.fOpcode + "'");
        }
        final List<String > args  = stmt.fArgs;
        final List<Integer> bytes = new ArrayList<>();

        switch (op.fForm) {
            case NONE  :
            case RET_CC:
                expectArgs(stmt, 0);
                bytes.add(op.fBase);
                break;

            case ALU_R: {
                if ((args.size() == 2) && "A".equalsIgnoreCase(args.get(0)) && !isRegisterName(args.get(1))) {
                    // полная форма немедленной команды: ADD A,34h == ADI 34h
                    bytes.add(op.fBase + 0x46);
                    bytes.add(evalByte(args.get(1), stmt.fLine));
                } else if ((args.size() == 1) && !isRegisterName(args.get(0))) {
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
                if ((dst == 6) && (src == 6)) {
                    throw new AsmError(stmt.fLine, "MOV M,M запрещён (это код HLT)");
                }
                bytes.add(0x40 | (dst << 3) | src);
                break;
            }

            case MVI:
                expectArgs(stmt, 2);
                bytes.add(0x06 | reg(args.get(0), stmt.fLine) << 3);
                bytes.add(evalByte(  args.get(1), stmt.fLine));
                break;

            case LXI:
                expectArgs(stmt, 2);
                bytes.add(0x01 |     rp(args.get(0), stmt.fLine) << 4);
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
                putWord(bytes, evalAddress(noString(args.get(0), stmt), stmt.fLine));
                break;

            case RST: {
                expectArgs(stmt, 1);
                final int n = eval(noString(args.get(0), stmt), stmt.fLine);
                if (n < 0 || n > 7) {
                    throw new AsmError(stmt.fLine, "RST: номер вне 0..7: " + n);
                }
                bytes.add(0xC7 | n << 3);
                break;
            }

            case PORT:
                expectArgs(stmt, 1);
                bytes.add(op.fBase);
                bytes.add(evalByte(noString(args.get(0), stmt), stmt.fLine));
                break;

            default:
                throw new AsmError(stmt.fLine, "неподдержанная форма команды " + stmt.fOpcode);
        }
        write(stmt, bytes);
    }

    private void expectArgs(final @NotNull Stmt stmt, final int count) {
        if (stmt.fArgs.size() != count) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал " + count + " операндов, есть " + stmt.fArgs.size());
        }
    }

    /**
     * Строковый литерал в операнде команды запрещён: в {@code DB} это строка,
     * а в адресе/порте/номере вектора он молча превратился бы в код символа.
     */
    @NotNull
    private String noString(final @NotNull String operand, final @NotNull Stmt stmt) {
        final char head = operand.charAt(0);
        if ((head == '\'') || (head == '\"')) {
            throw new AsmError(stmt.fLine, "строка в операнде " + stmt.fOpcode);
        }
        return operand;
    }

    /**
     * Операнд АЛУ: принимает и короткую форму ({@code ADD B}), и полную
     * ({@code ADD A,B} — так печатает дизассемблер).
     */
    @NotNull
    private String aluOperand(final @NotNull Stmt stmt, final @NotNull List<String> args) {
        if (args.size() == 1) {
            return args.get(0);
        }
        if ((args.size() == 2) && "A".equalsIgnoreCase(args.get(0)) && isRegisterName(args.get(1))) {
            return args.get(1);
        }
        throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 1 операнда или форму '"
                + stmt.fOpcode + " A,r', есть " + args.size() + " операндов");
    }

    //=-= Регистры =-=

    private int reg(final @NotNull String token, final int lineNo) {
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

    private int rp(final @NotNull String token, final int lineNo) {
        switch (token.toUpperCase()) {
            case "B" : return 0;
            case "D" : return 1;
            case "H" : return 2;
            case "SP": return 3;
            default  : throw new AsmError(lineNo, "не регистровая пара '" + token + "'");
        }
    }

    private int rpBd(final @NotNull String token, final int lineNo) {
        switch (token.toUpperCase()) {
            case "B": return 0;
            case "D": return 1;
            default : throw new AsmError(lineNo, "ожидалась пара B или D: '" + token + "'");
        }
    }

    private int rp2(final @NotNull String token, final int lineNo) {
        switch (token.toUpperCase()) {
            case "B"  : return 0;
            case "D"  : return 1;
            case "H"  : return 2;
            case "PSW": return 3;
            default   : throw new AsmError(lineNo, "не пара PUSH/POP '" + token + "'");
        }
    }

    // -= Выражения =-

    /**
     * Вычисляет выражение с текущими символами. Значения — знаковый int;
     * диапазоны проверяют потребители ({@code DB}, адреса).
     *
     * @throws AsmError при синтаксической ошибке, а в строгом проходе — и
     *                  при неизвестном символе
     */
    private int eval(final @NotNull String expression, final int lineNo) {
        fUnresolved = false;
        return new Expr(expression, lineNo, fPc).evaluate();
    }

    private int evalByte(final @NotNull String expression, final int lineNo) {
        final int value = eval(expression, lineNo);
        // Окно байта как у макроассемблеров Microsoft: -128..255. Более ранний
        // период (-256..-129) заворачивался в FFh..01h молча и маскировал опечатку.
        if ((value < -128) || (value > 255)) {
            throw new AsmError(lineNo, value + " не байт");
        }
        return value & 0xFF;
    }

    private int evalWord(final @NotNull String expression, final int lineNo) {
        final int value = eval(expression, lineNo);
        // Окно слова: -32768..65535; период ниже (-65536..-32769) заворачивался молча.
        if ((value < -32768) || (value > 0xFFFF)) {
            throw new AsmError(lineNo, value + " не слово");
        }
        return value & 0xFFFF;
    }

    private int evalAddress(final @NotNull String expression, final int lineNo) {
        final int value = eval(expression, lineNo);
        if ((value < 0) || (value > 0xFFFF)) {
            throw new AsmError(lineNo, "адрес " + String.format(HEX16_FMT, value & 0xFFFF) + " некорректен");
        }
        return value;
    }

    private int evalNonNegative(final @NotNull String expression, final int lineNo, final @NotNull String what) {
        final int value = eval(expression, lineNo);
        if ((value < 0) || (value > 0x10000)) {
            throw new AsmError(lineNo, what + ": некорректный размер " + value);
        }
        return value;
    }

    // -= Вывод =-

    /**
     * Записывает байты инструкции в образ (emit) или двигает счётчик.
     *
     * <p>Повторная запись уже занятого адреса (вернулись {@code ORG} на метку,
     * написанную выше) не отвергается — так собираются исходники с обратным
     * {@code ORG} на начало, — но в листинге строка помечается предупреждением:
     * молча затирать байты нельзя, иначе ошибка исходника не видна вовсе. Общее
     * число перезаписанных адресов попадает в строку {@code OK}
     * ({@code overwritten=}) и в {@link Result#getOverwritten()}.</p>
     */
    private void write(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        final int start = fPc;
        advance(start, bytes.size(), stmt.fLine);
        if (bytes.isEmpty()) {
            return;
        }
        if ((fOrigin > start) || (fOrigin < 0)) {
             fOrigin = start;
        }
        if (fEmit) {
            int overwritten = -1;
            for (int i = 0; i < bytes.size(); i++) {
                if (fImage.containsKey(start + i)) {
                    if (overwritten < 0) {
                        overwritten = start + i;
                    }
                    fOverwritten++;
                }
            }
            for (int i = 0; i < bytes.size(); i++) {
                fImage.put(start + i, bytes.get(i) & 0xFF);
            }
            addListing(start, bytes, stmt, overwritten);
        }
    }

    /** Добавляет строку листинга. Адрес {@code -1} означает «адреса нет». */
    private void addListing(final int address, final @NotNull Stmt stmt) {
        addListing(address, null, stmt, -1);
    }

    /**
     * Добавляет строку листинга с необязательной пометкой о перезаписи адреса.
     *
     * @param overwritten первый перезаписанный адрес или -1
     */
    private void addListing(final           int           address,
                            final @Nullable List<Integer> bytes  ,
                            final @NotNull  Stmt          stmt   ,
                            final           int           overwritten) {

        final String note = (overwritten < 0)
                ? ""
                : (" ;!!! перезапись " + String.format(HEX16_FMT, overwritten & 0xFFFF));
        if (bytes == null) {
            fListing.add(formatListing(address, "", stmt) + note);
            return;
        }
        final StringBuilder sb = new StringBuilder();
        for (final int b : bytes) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%02X", b & 0xFF));
        }
        final String bytesText = sb.toString();
        if (bytes.size()  > LISTING_BYTES) {
            final int cut = LISTING_BYTES * 3 - 1;
            fListing.add(formatListing(address, bytesText.substring(0, cut), stmt) + note);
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
            fListing.add(formatListing(address, bytesText, stmt) + note);
        }
    }

    /** Строка листинга для резерва DS: вместо байтов — метка резерва. */
    private void addListingReserve(final int address, final int count, final @NotNull Stmt stmt) {
        fListing.add(formatListing(address, "(рез " + String.format(HEX16_FMT, count & 0xFFFF) + ')', stmt));
    }

    /** Выравнивает одну строку листинга; адрес {@code -1} — пустые четыре позиции. */
    @NotNull
    private static String formatListing(final int address, final @NotNull String bytesText, final @NotNull Stmt stmt) {
        final String addr = (address < 0) ? "    " : String.format("%04X", address & 0xFFFF);
        return String.format("%s  %-23s %5d  %s", addr, bytesText, stmt.fLine, stmt.fText);
    }

    @NotNull
    private static String fmtHex(final int value) {
        return String.format(HEX16_FMT, value & 0xFFFF);
    }

    /** Результат трансляции. */
    public static final class Result {

        private final byte[] fImage;
        private final int   fOrigin;
        private final Map<String, Integer> fSymbols;
        private final List<String> fListing;
        private final List<String> fErrors;
        private final int   fOverwritten;

        Result(final byte[] image ,
               final  int   origin,
               final  Map<String, Integer> symbols,
               final List<String> listing,
               final List<String> errors,
               final  int   overwritten) {

            fImage       = image      ;
            fOrigin      = origin     ;
            fSymbols     = symbols    ;
            fListing     = listing    ;
            fErrors      = errors     ;
            fOverwritten = overwritten;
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
         * Число адресов, записанных повторно при сборке образа; у каждой
         * перезаписи в листинге стоит пометка «;!!! перезапись», итоговая
         * сумма дублируется в строке {@code OK}.
         *
         * @return число перезаписанных адресов (0 — их нет)
         */
        public int getOverwritten() {
            return fOverwritten;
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
    private void define(final @NotNull String name, final int value, final int lineNo) {
        final Integer old = fSymbols.get(name);
        if ((old != null) && !fStrict && (old != value)) {
            // Промежуточный раунд: значение ещё уточняется, перезапись допустима.
            fSymbols.put(name, value);
            return;
        }
        if ((old != null) && (old != value)) {
            throw new AsmError(lineNo, "повтор имени " + name + ": " + fmtHex(old) + " и " + fmtHex(value));
        }
        fSymbols.put(name, value);
    }

    /** Собирает непрерывный бинарный образ, проверяя дыры вне резерва DS. */
    private byte[] buildBlob() {
        if (fImage.isEmpty() && fReserved.isEmpty()) {
            fErrors.add("образ не заполнялся");
            return new byte[0];
        }
        // Резерв DS тоже задаёт границы образа: иначе хвост, состоящий только
        // из DS-зон, считался бы за концом образа и терялся молча.
        int low  = fOrigin;
        int high = Integer.MIN_VALUE;
        if (!fImage.isEmpty()) {
            high = fImage.lastKey();
        }
        for (final int[] range : fReserved) {
            high = Math.max(high, range[0] + range[1] - 1);
        }
        if (high > 0xFFFF) {
            fErrors.add("адрес " + fmtHex(high) + " выходит за 64 КБ (начало " + fmtHex(low) + ")");
            return new byte[0];
        }
        final byte[] blob = new byte[high - low + 1];

        // Индекс зарезервированных диапазонов.
        boolean[] reserved = new boolean[blob.length];
        for (final int[] range : fReserved) {
             final int from = Math.max(range[0], low);
             final int   to = Math.min(range[0] + range[1] - 1, high);
             for ( int    a = from; a <= to; a++) {
                 reserved[a - low] = true;
            }
        }

        // Дыры: диапазоны адресов без байтов и вне DS-резерва.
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
        final    int fLine;
        final String fText;
        final List<String> fArgs = new ArrayList<>();

        @Nullable  String  fLabel ;
        @Nullable  String  fOpcode;
        /** Ошибка этапа разбора: бросается заново в каждом пассе, чтобы попасть в общий список. */
        @Nullable  AsmError fParseError;

        Stmt(final int line, @Nullable final String text) {
            fLine = line;
            fText = text == null ? "" : text;
        }

        @NotNull
        String opcodeUpper() {
            return fOpcode == null ? "" : fOpcode.toUpperCase();
        }
    }

    /**
     * Отказ чтения параметров или исходника: текст сообщения годен для
     * печати пользователю как есть.
     */
    public static final class UsageError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageError(final String message) {
            super(message);
        }
    }

    /** Результат разбора одной строки: метка, мнемоника, операнды, хвостовая запятая. */
    private static final class StatementParts {
        final List<String> fArgs = new ArrayList<>();

        @Nullable String fLabel ;
        @Nullable String fOpcode;
        @Nullable String fOpcodeUpper  ;
        @Nullable String fContDirective;
    }

    /** Выражение: лексер и вычисление с приоритетами OR, XOR, AND, +- , умножение-деление-MOD, унарный минус. */
    private final class Expr {
        private final String fSrc ;
        private final    int fLine;
        private final    int fHere;
        private final List<Object> fToks = new ArrayList<>();

        private int fPos;

        Expr(final @NotNull String src, final int lineNo, final int here) {
            fSrc  = src   ;
            fLine = lineNo;
            fHere = here  ;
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
                    if (((i + 1) < fSrc.length()) && (fSrc.charAt(i + 1) == quote)) {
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
         * <p>Формы чисел — как в TASM: десятичная (с суффиксом {@code D}),
         * шестнадцатеричная (с суффиксом {@code h}) и двоичная (с суффиксом
         * {@code b}, только цифры 0/1). Суффикс {@code h} проверяется первым,
         * поэтому {@code 0BH} остаётся шестнадцатеричным числом.</p>
         *
         * <p>Суффикс {@code b} не отнимается у десятичного числа с цифрами
         * сверх 0/1: {@code 13d,1b,3} — это 1 в списке {@code DB}, а не битая
         * запись. Поэтому двоичный разбор принимается только когда весь
         * остаток слова состоит из 0 и 1.</p>
         */
        @NotNull
        private Object parseAtom(final @NotNull String word) {
            if (word.isEmpty()) {
                throw error("пустая лексема в выражении '" + fSrc + "'");
            }
            final char last = word.charAt(word.length() - 1);
            if (((last == 'h') || (last == 'H')) && (word.length() >= 2) && isHexDigits(word.substring(0, word.length() - 1))) {
                return parseLiteral(word.substring(0, word.length() - 1), 16, word);
            }
            if (((last == 'b') || (last == 'B')) && (word.length() >= 2)) {
                final String digits = word.substring(0, word.length() - 1);
                if (isBinaryDigits(digits)) {
                    if (digits.length() > 31) {
                        throw error("двоичное число не помещается в 32 бита");
                    }
                    return Integer.parseInt(digits, 2);
                }
            }
            if (((last == 'd') || (last == 'D')) && isDecimalDigits(word.substring(0, word.length() - 1))) {
                return parseLiteral(word.substring(0, word.length() - 1), 10, word);
            }
            if (isDecimalDigits(word)) {
                return parseLiteral(word, 10, word);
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
                    if (fEquLabels.contains(word)) {
                        throw new AsmError(fLine, "цикл или неразрешимая ссылка в EQU " + word,
                                  AsmError.KIND_UNKNOWN_SYMBOL);
                    }
                    throw new AsmError(fLine, "неизвестный символ '" + word + "'", AsmError.KIND_UNKNOWN_SYMBOL);
                }
                fUnresolved = true;
                return 0;
            }
            return symbol;
        }

        /**
         * Числовой литерал без учёта суффикса. Переполнение int даёт
         * ассемблерную диагностику, а не NumberFormatException сквозь все
         * проходы (у двоичной формы своя проверка длины выше).
         */
        private int parseLiteral(final @NotNull String digits, final int radix, final @NotNull String word) {
            final long parsed;
            try {
                parsed = Long.parseLong(digits, radix);
            } catch (final NumberFormatException e) {
                throw error("число не помещается в 32 бита '" + word + "'");
            }
            if ((parsed < Integer.MIN_VALUE) || (parsed > Integer.MAX_VALUE)) {
                throw error("число не помещается в 32 бита '" + word + "'");
            }
            return (int) parsed;
        }

        /**
         * Зарезервированные сокращения ассемблеров RAMFOS: {@code C<xx>} —
         * подпрограммы монитора (0C800h + xxh), {@code T<xx>} — функции ОС
         * RAM-диска (0F800h + xxh), xx — ровно две hex-цифры. Действуют, только
         * если имя не определено меткой или EQU.
         */
        @Nullable
        private Integer reservedAddress(final @NotNull String word) {
            if ((word.length() != 3) || ((word.charAt(0) != 'C') && (word.charAt(0) != 'T'))) {
                return null;
            }
            final String digits = word.substring(1);
            if (!isHexDigits(digits)) {
                return null;
            }
            final int base = (word.charAt(0) == 'C') ? 0xC800 : 0xF800;
            return base + Integer.parseInt(digits, 16);
        }

        private boolean isHexDigits(final @NotNull String s) {
            if (s.isEmpty()) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                final char ch = s.charAt(i);
                if (!(((ch >= '0') && (ch <= '9')) || ((ch >= 'a') && (ch <= 'f')) || ((ch >= 'A') && (ch <= 'F')))) {
                    return false;
                }
            }
            return true;
        }

        private boolean isDecimalDigits(final @NotNull String s) {
            if (s.isEmpty()) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                final char ch = s.charAt(i);
                if ((ch < '0') || (ch > '9')) {
                    return false;
                }
            }
            return true;
        }

        private boolean isBinaryDigits(final @NotNull String s) {
            if (s.isEmpty()) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                final char ch = s.charAt(i);
                if ((ch != '0') && (ch != '1')) {
                    return false;
                }
            }
            return true;
        }

        private boolean isOperator(final @NotNull Object token, final @NotNull String op) {
            return token instanceof String && token.equals(op);
        }

        private int orLevel() {
            int value = xorLevel();
            while ((fPos < fToks.size()) && isOperator(fToks.get(fPos), "OR")) {
                   fPos++;
                   value |= xorLevel();
            }
            return value;
        }

        private int xorLevel() {
            int value = andLevel();
            while ((fPos < fToks.size()) && isOperator(fToks.get(fPos), "XOR")) {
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
                    value = divide(value, unary());
                } else if (isOperator(token, "MOD")) {
                    fPos++;
                    value = modulo(value, unary());
                } else {
                    break;
                }
            }
            return value;
        }

        /** Деление с диагностикой вместо ArithmeticException. */
        private int divide(final int dividend, final int divisor) {
            if (divisor == 0) {
                throw error("деление на ноль в '" + fSrc + "'");
            }
            if ((dividend == Integer.MIN_VALUE) && (divisor == -1)) {
                throw error("переполнение при делении в '" + fSrc + "'");
            }
            return dividend / divisor;
        }

        /** Остаток от деления: то же, что {@link #divide}, для MOD. */
        private int modulo(final int dividend, final int divisor) {
            if (divisor == 0) {
                throw error("деление на ноль в '" + fSrc + "'");
            }
            return dividend % divisor;
        }

        private int unary() {
            if ((fPos < fToks.size()) && isOperator(fToks.get(fPos), "-")) {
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
                if ((fPos >= fToks.size()) || !isOperator(fToks.get(fPos), ")")) {
                    throw error("нет ')' в '" + fSrc + "'");
                }
                fPos++;
                return value;
            }
            throw error("неожиданная лексема в '" + fSrc + "'");
        }
    }
}
