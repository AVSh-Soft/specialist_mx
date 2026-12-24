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
 * Двухпроходный ассемблер процессора Zilog NMOS Z80: консольный инструмент
 * трансляции исходников в образ. Соглашения синтаксиса те же, что у
 * {@link Asm8080} (CP/M-стиль, директивы ORG/EQU/DB/DW/DS, те же выражения),
 * отличие — в наборе команд Z80 и разборе операндов.
 *
 * <pre>
 * java -cp specialist_mx.jar ru.avsh.specialist.mx.tools.AsmZ80 файл.asm \
 *      --enc koi8-r -o файл.bin --lst файл.lst
 * </pre>
 *
 * <p>Кодировка по умолчанию — KOI8-R; {@code --enc} принимает любое имя
 * из {@code java.nio.charset}. Автоподмены нет: файл в UTF-8 при
 * однобайтовой кодировке отвергается с подсказкой.</p>
 *
 * <p>Синтаксис, формы чисел, сокращения RAMFOS и правила сборки образа —
 * {@code docs/asmz80.md} в репозитории.</p>
 *
 * @author AVSh
 */
public final class AsmZ80 {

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

    private AsmZ80(final @NotNull Charset charset, final @NotNull List<Stmt> stmts) {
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
        final String clean = source.startsWith("\uFEFF") ? source.substring(1) : source;
        final AsmZ80  asm  = new AsmZ80(charset, parse(clean));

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
     * <pre>AsmZ80 источник [--enc имя] [-o файл.bin] [--lst файл.lst]</pre>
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
            throw new UsageError("использование: AsmZ80 источник [--enc имя] [-o файл.bin] [--lst файл.lst]");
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
            lines.add("; AsmZ80: " + srcPath);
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
                .replace("операнда", "operand")
                .replace("операнд", "operand")
                .replace("требует", "requires")
                .replace("зарезервированное имя", "reserved name")
                .replace("пустая метка", "empty label")
                .replace("пустая лексема", "empty token")
                .replace("мусор в конце выражения", "trailing garbage")
                .replace("мусор после закрывающей скобки", "garbage after closing parenthesis")
                .replace("неожиданная лексема", "unexpected token")
                .replace("обрыв выражения", "incomplete expression")
                .replace("нет ')' в", "missing ')' in")
                .replace("деление на ноль", "division by zero")
                .replace("переполнение при делении", "division overflow")
                .replace("выходит за 64 КБ", "overflows 64 KB")
                .replace("не регистровая пара", "not a register pair")
                .replace("не пара PUSH/POP", "not a PUSH/POP pair")
                .replace("не пара HL", "not the HL pair")
                .replace("не 8-битный регистр", "not an 8-bit register")
                .replace("операнд не подходит", "invalid operand")
                .replace("не условие", "not a condition")
                .replace("не индексный регистр", "not an index register")
                .replace("смещение вне диапазона", "displacement out of range")
                .replace("переход за пределы диапазона", "relative jump out of range")
                .replace("бит вне 0..7", "bit index out of 0..7")
                .replace("режим вне 0..2", "interrupt mode out of 0..2")
                .replace("номер вне 0..7", "index out of 0..7")
                .replace("некосвенная ячейка", "not an indirect cell")
                .replace("ожидался аккумулятор A", "expected accumulator A")
                .replace("цикл или неразрешимая ссылка в EQU", "EQU cycle or unresolved reference")
                .replace("(цикл?)", "(cycle?)")
                .replace("не сходится", "does not settle")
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

    /** Обрезает комментарий с учётом строковых литералов и суффикса AF'. */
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
                if (ch == '\'') {
                    if (isWordTailPosition(out)) {
                        // Апостроф за буквой — часть имени (регистр AF'), не литерал.
                        out.append(ch);
                        continue;
                    }
                    quote = '\'';
                } else if (ch == '\"') {
                    quote = ch;
                }
                out.append(ch);
            }
        }
        return out.toString();
    }

    /**
     * Стоит ли апостроф на месте части слова: предыдущий выведенный символ —
     * буква, цифра или '_' (так AF' остаётся одним словом, а 'text' — литералом).
     */
    private static boolean isWordTailPosition(final @NotNull StringBuilder tail) {
        return (tail.length() > 0)
            && Character.isLetterOrDigit(tail.charAt(tail.length() - 1));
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

    /** Занято ли слово мнемоникой, директивой или регистром Z80 (меткой быть не может). */
    private static boolean isKeyword(final @NotNull String word) {
        final String upper = word.toUpperCase();
        switch (upper) {
            case "ORG": case "END" : case "EQU": case "DB"  : case "DEFB":
            case "DW" : case "DEFW": case "DS" : case "DEFS":
                return true;
            default:
                return AsmZ80OpTable.isReservedWord(word);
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
            } else if (ch == '\'') {
                if (isWordTailPosition(cur)) {
                    // Апостроф за буквой — часть имени (регистр AF').
                    cur.append(ch);
                } else {
                    quote = '\'';
                    cur.append(ch);
                }
            } else if (ch == '\"') {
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
                if (AsmZ80OpTable.isReservedWord(name)) {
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

    //=-= Команды Z80 =-=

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

    /** Разобранный операнд команды Z80: вид, слот и текст для диагностики. */
    private static final class Operand {
        final int fKind;
        final int fReg;
        @Nullable final String fExpr;
        final String fText;

        Operand(final int kind, final int reg, final @Nullable String expr, final @NotNull String text) {
            fKind = kind;
            fReg  = reg ;
            fExpr = expr;
            fText = text;
        }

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

    private void doInstruction(final @NotNull Stmt stmt) {
        final AsmZ80OpTable.Op op = AsmZ80OpTable.get(stmt.fOpcode);
        if (op == null) {
            throw new AsmError(stmt.fLine, "неизвестная команда '" + stmt.fOpcode + "'");
        }
        final List<Integer> bytes = new ArrayList<>();
        switch (op.fForm) {
            case NONE:
                expectArgs(stmt, 0);
                addCode(op, bytes);
                break;

            case ALU8   : doAlu8   (op, stmt, bytes); break;
            case INC_DEC: doIncDec (op, stmt, bytes); break;
            case LD     : doLd     (    stmt, bytes); break;
            case PUSH_POP: doPm   (op, stmt, bytes); break;
            case EX     : doEx     (    stmt, bytes); break;
            case RET_CC : doRetCc  (    stmt, bytes); break;
            case JP     : doJp     (    stmt, bytes); break;
            case REL    : doRel    (    stmt, bytes); break;
            case CALL   : doCall   (    stmt, bytes); break;
            case RST    : doRst    (    stmt, bytes); break;
            case PORT   : doPort   (    stmt, bytes); break;
            case SHIFT  : doShift  (op, stmt, bytes); break;
            case BITOPS : doBitOps (op, stmt, bytes); break;
            case IM     : doIm     (    stmt, bytes); break;

            default:
                throw new AsmError(stmt.fLine, "неподдержанная форма команды " + stmt.fOpcode);
        }
        write(stmt, bytes);
    }

    /** Записывает команду из префикса и кода (без операндов). */
    private static void addCode(final @NotNull AsmZ80OpTable.Op op, final @NotNull List<Integer> bytes) {
        if (op.fPrefix != 0) {
            bytes.add(op.fPrefix);
        }
        bytes.add(op.fBase);
    }

    /**
     * АЛУ с 8-битным операндом и (для ADD/ADC/SBC) с парой: первый операнд A
     * опционален (так печатает дизассемблер для SUB/AND/XOR/OR/CP и допускает
     * полный синтаксис документации для ADD A,B), пара ведёт в 16-битную ветку.
     */
    private void doAlu8(final @NotNull AsmZ80OpTable.Op op, final @NotNull Stmt stmt,
                        final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(stmt);
        if (ops.length == 2) {
            if (isPairOperand(ops[0])) {
                doAlu16(stmt, ops[0], ops[1], bytes);
                return;
            }
            if (!ops[0].isReg8(7)) {
                throw new AsmError(stmt.fLine, stmt.fOpcode
                        + ": ожидался аккумулятор A, есть '" + ops[0].fText + "'");
            }
            emitAlu8(op, stmt, ops[1], bytes);
            return;
        }
        if (ops.length != 1) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 1..2 операндов, есть " + ops.length);
        }
        if (isPairOperand(ops[0])) {
            // ADD HL без второго операнда бессмысленна; даем стандартное сообщение
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 2 операндов, есть 1");
        }
        emitAlu8(op, stmt, ops[0], bytes);
    }

    /** Пара в первом операнде: только HL/IX/IY участвуют в 16-битных ADD/ADC/SBC. */
    private static boolean isPairOperand(final @Nullable Operand opd) {
        return (opd != null) && (opd.fKind == OPD_REG16)
               && ((opd.fReg == 2) || (opd.fReg == 4) || (opd.fReg == 5));
    }

    /** 8-битная АЛУ-форма: слот регистра, (HL), (IX+d)/(IY+d) или непосредственный байт. */
    private void emitAlu8(final @NotNull AsmZ80OpTable.Op op, final @NotNull Stmt stmt,
                          final @Nullable Operand opd, final @NotNull List<Integer> bytes) {

        if (opd == null) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": нет операнда");
        }
        switch (opd.fKind) {
            case OPD_REG8:
                bytes.add(op.fBase | opd.fReg);
                return;

            case OPD_C:
                bytes.add(op.fBase | 1);
                return;

            case OPD_MEM:
                if (opd.isMem(2)) {                            // (HL)
                    bytes.add(op.fBase | 6);
                    return;
                }
                if (opd.isMem(6) || opd.isMem(7)) {            // (IX+d)/(IY+d)
                    bytes.add(prefixOfCell(opd));
                    bytes.add(op.fBase | 6);
                    bytes.add(displacement(opd, stmt) & 0xFF);
                    return;
                }
                break;

            case OPD_IMM:
                // Непосредственные формы сидят на 46h выше r-форм: 80h -> C6h.
                // Символьные литералы в иммедиате законны ('A' = код байта).
                bytes.add(op.fBase + 0x46);
                bytes.add(evalByte(opd.fExpr, stmt.fLine));
                return;

            default:
                break;
        }
        throw new AsmError(stmt.fLine, stmt.fOpcode + ": операнд не подходит '" + opd.fText + "'");
    }

    /** 16-битные ADD HL,rp / ADD IX|IY,pp / ADC HL,ss / SBC HL,ss. */
    private void doAlu16(final @NotNull Stmt stmt, final @NotNull Operand dst,
                         final @NotNull Operand src, final @NotNull List<Integer> bytes) {

        final String mnemonic = stmt.opcodeUpper();
        if ("ADD".equals(mnemonic)) {
            if (dst.fReg == 2) {                               // ADD HL,rp
                bytes.add(0x09 | rpSlot(src, stmt, "ADD") << 4);
                return;
            }
            if ((dst.fReg == 4) || (dst.fReg == 5)) {          // ADD IX/IY,pp
                bytes.add((dst.fReg == 4) ? 0xDD : 0xFD);
                bytes.add(0x09 | indexRpSlot(src, stmt, "ADD") << 4);
                return;
            }
            throw new AsmError(stmt.fLine, "ADD: не регистровая пара '" + dst.fText + "'");
        }
        if ("ADC".equals(mnemonic) || "SBC".equals(mnemonic)) {
            if (dst.fReg != 2) {
                throw new AsmError(stmt.fLine, stmt.fOpcode + ": не пара HL '" + dst.fText + "'");
            }
            bytes.add(0xED);
            // ADC HL,ss = ED 4A|ss<<4; SBC HL,ss = ED 42|ss<<4
            bytes.add(("ADC".equals(mnemonic) ? 0x4A : 0x42) | rpSlot(src, stmt, mnemonic) << 4);
            return;
        }
        throw new AsmError(stmt.fLine, mnemonic + ": не регистровая пара '" + dst.fText + "'");
    }

    /** Слот пары 0..3 (BC,DE,HL,SP). */
    private int rpSlot(final @Nullable Operand opd, final @NotNull Stmt stmt, final @NotNull String what) {
        if ((opd != null) && (opd.fKind == OPD_REG16) && (opd.fReg <= 3)) {
            return opd.fReg;
        }
        throw new AsmError(stmt.fLine, what + ": не регистровая пара '"
                + ((opd == null) ? "" : opd.fText) + "'");
    }

    /** Слот индексной пары для ADD IX/IY: BC=0, DE=1, свой индексный=2, SP=3. */
    private int indexRpSlot(final @Nullable Operand opd, final @NotNull Stmt stmt, final @NotNull String what) {
        if (opd != null) {
            if (opd.fKind == OPD_REG16) {
                switch (opd.fReg) {
                    case 0: case 1: return opd.fReg;
                    case 4: case 5: return 2;
                    case 3: return 3;
                    default: break;
                }
            }
        }
        throw new AsmError(stmt.fLine, what + ": не индексный регистр '"
                + ((opd == null) ? "" : opd.fText) + "'");
    }

    /** INC/DEC над регистром, (HL)/(IX+d)/(IY+d) или парой (включая IX/IY). */
    private void doIncDec(final @NotNull AsmZ80OpTable.Op op, final @NotNull Stmt stmt,
                          final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(stmt);
        if (ops.length != 1) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 1 операнда, есть " + ops.length);
        }
        final boolean inc = "INC".equals(stmt.opcodeUpper());
        final Operand opd = ops[0];
        switch (opd.fKind) {
            case OPD_REG8: case OPD_C:
                bytes.add((inc ? 0x04 : 0x05) | wantReg8(opd, stmt, stmt.fOpcode) << 3);
                return;

            case OPD_MEM:
                if (opd.isMem(2)) {                            // (HL)
                    bytes.add(inc ? 0x34 : 0x35);
                    return;
                }
                if (opd.isMem(6) || opd.isMem(7)) {            // (IX+d)/(IY+d)
                    bytes.add(prefixOfCell(opd));
                    bytes.add(inc ? 0x34 : 0x35);
                    bytes.add(displacement(opd, stmt) & 0xFF);
                    return;
                }
                break;

            case OPD_REG16:
                if (opd.fReg <= 3) {
                    bytes.add((inc ? 0x03 : 0x0B) | opd.fReg << 4);
                    return;
                }
                if ((opd.fReg == 4) || (opd.fReg == 5)) {      // INC/DEC IX|IY
                    bytes.add(prefixOfPair(opd));
                    bytes.add(inc ? 0x23 : 0x2B);
                    return;
                }
                break;

            default:
                break;
        }
        throw new AsmError(stmt.fLine, stmt.fOpcode + ": операнд не подходит '" + opd.fText + "'");
    }

    /**
     * Семейство LD: восьмибитные передачи (включая (HL)/(IX+d)/(IY+d)),
     * 16-битные пары, память (nn), SP и регистры I/R.
     */
    private void doLd(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        expectArgs(stmt, 2);
        final Operand dst = operand(stmt.fArgs.get(0), stmt);
        final Operand src = operand(stmt.fArgs.get(1), stmt);

        switch (dst.fKind) {
            case OPD_REG8: case OPD_C: {
                final int slot = wantReg8(dst, stmt, "LD");
                switch (src.fKind) {
                    case OPD_REG8: case OPD_C:
                        bytes.add(0x40 | slot << 3 | wantReg8(src, stmt, "LD"));
                        return;

                    case OPD_REG_I: case OPD_REG_R:
                        // LD A,I / LD A,R — приемник обязан быть аккумулятором
                        if (slot == 7) {
                            bytes.add(0xED);
                            bytes.add((src.fKind == OPD_REG_I) ? 0x57 : 0x5F);
                            return;
                        }
                        break;

                    case OPD_MEM:
                        switch (src.fReg) {
                            case 2:                                  // (HL)
                                bytes.add(0x40 | slot << 3 | 6);
                                return;

                            case 6: case 7:                          // (IX+d)/(IY+d)
                                bytes.add(prefixOfCell(src));
                                bytes.add(0x40 | slot << 3 | 6);
                                bytes.add(displacement(src, stmt) & 0xFF);
                                return;

                            case 0: case 1: case 5:                  // (BC),(DE),(nn)
                                if (slot == 7) {
                                    if (src.fReg == 0) { bytes.add(0x0A); return; }
                                    if (src.fReg == 1) { bytes.add(0x1A); return; }
                                    bytes.add(0x3A);
                                    putWord(bytes, memAddress(src, stmt));
                                    return;
                                }
                                break;

                            default:
                                break;
                        }
                        break;

                    case OPD_IMM:
                        bytes.add(0x06 | slot << 3);
                        bytes.add(evalByte(src.fExpr, stmt.fLine));
                        return;

                    default:
                        break;
                }
                break;
            }

            case OPD_REG_I: case OPD_REG_R:
                // LD I,A / LD R,A — источник обязан быть аккумулятором
                if (src.isReg8(7)) {
                    bytes.add(0xED);
                    bytes.add((dst.fKind == OPD_REG_I) ? 0x47 : 0x4F);
                    return;
                }
                break;

            case OPD_REG16: {
                switch (dst.fReg) {
                    case 0: case 1: case 2: case 3: {
                        switch (src.fKind) {
                            case OPD_IMM:
                                bytes.add(0x01 | dst.fReg << 4);
                                putWord(bytes, evalWord(src.fExpr, stmt.fLine));
                                return;

                            case OPD_MEM:
                                if (src.isMem(5)) {              // rp,(nn)
                                    if (dst.fReg == 2) {         // LD HL,(nn)
                                        bytes.add(0x2A);
                                    } else {
                                        bytes.add(0xED);
                                        bytes.add(0x4B | dst.fReg << 4);
                                    }
                                    putWord(bytes, memAddress(src, stmt));
                                    return;
                                }
                                break;

                            case OPD_REG16:
                                if ((dst.fReg == 3) && (src.fReg == 2)) {   // LD SP,HL
                                    bytes.add(0xF9);
                                    return;
                                }
                                if ((dst.fReg == 3)                         // LD SP,IX/IY
                                    && ((src.fReg == 4) || (src.fReg == 5))) {
                                    bytes.add(prefixOfPair(src));
                                    bytes.add(0xF9);
                                    return;
                                }
                                break;

                            default:
                                break;
                        }
                        break;
                    }

                    case 4: case 5: {
                        final int prefix = (dst.fReg == 4) ? 0xDD : 0xFD;
                        switch (src.fKind) {
                            case OPD_IMM:                        // LD IX|IY,nn
                                bytes.add(prefix);
                                bytes.add(0x21);
                                putWord(bytes, evalWord(src.fExpr, stmt.fLine));
                                return;

                            case OPD_MEM:
                                if (src.isMem(5)) {              // IX,(nn)
                                    bytes.add(prefix);
                                    bytes.add(0x2A);
                                    putWord(bytes, memAddress(src, stmt));
                                    return;
                                }
                                break;

                            default:
                                break;
                        }
                        break;
                    }

                    default:
                        break;                                   // AF/AF' — не нагрузка LD
                }
                break;
            }

            case OPD_MEM: {
                switch (dst.fReg) {
                    case 6: case 7: {                            // (IX+d)/(IY+d)
                        final int prefix = prefixOfCell(dst);
                        switch (src.fKind) {
                            case OPD_REG8: case OPD_C:
                                bytes.add(prefix);
                                bytes.add(0x70 | wantReg8(src, stmt, "LD"));
                                bytes.add(displacement(dst, stmt) & 0xFF);
                                return;

                            case OPD_IMM:
                                bytes.add(prefix);
                                bytes.add(0x36);
                                bytes.add(displacement(dst, stmt) & 0xFF);
                                bytes.add(evalByte(src.fExpr, stmt.fLine));
                                return;

                            default:
                                break;
                        }
                        break;
                    }

                    case 0:                                      // (BC),A
                        if (src.isReg8(7)) { bytes.add(0x02); return; }
                        break;

                    case 1:                                      // (DE),A
                        if (src.isReg8(7)) { bytes.add(0x12); return; }
                        break;

                    case 2:                                      // (HL),r / (HL),n
                        switch (src.fKind) {
                            case OPD_REG8: case OPD_C:
                                bytes.add(0x70 | wantReg8(src, stmt, "LD"));
                                return;

                            case OPD_IMM:
                                bytes.add(0x36);
                                bytes.add(evalByte(src.fExpr, stmt.fLine));
                                return;

                            default:
                                break;
                        }
                        break;

                    case 5: {                                    // (nn),...
                        final int addr = memAddress(dst, stmt);
                        if (src.isReg8(7)) {                     // (nn),A
                            bytes.add(0x32);
                            putWord(bytes, addr);
                            return;
                        }
                        if (src.isReg16(2)) {                    // (nn),HL
                            bytes.add(0x22);
                            putWord(bytes, addr);
                            return;
                        }
                        if ((src.isReg16(4)) || (src.isReg16(5))) {   // (nn),IX|IY
                            bytes.add(prefixOfPair(src));
                            bytes.add(0x22);
                            putWord(bytes, addr);
                            return;
                        }
                        if ((src.isReg16(0)) || (src.isReg16(1)) || (src.isReg16(3))) {
                            bytes.add(0xED);                     // (nn),rp
                            bytes.add(0x43 | src.fReg << 4);
                            putWord(bytes, addr);
                            return;
                        }
                        break;
                    }

                    default:
                        break;                                   // (C),(SP) — не нагрузка LD
                }
                break;
            }

            default:
                break;
        }
        throw new AsmError(stmt.fLine, "LD: операнд не подходит '" + dst.fText + ", " + src.fText + "'");
    }

    /** PUSH/POP пары BC/DE/HL/AF и индексных IX/IY. */
    private void doPm(final @NotNull AsmZ80OpTable.Op op, final @NotNull Stmt stmt,
                      final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(stmt);
        if (ops.length != 1) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 1 операнда, есть " + ops.length);
        }
        final Operand opd = ops[0];
        if (opd.isReg16(6)) {                              // AF — четвёртая пара стека
            bytes.add(op.fBase | 3 << 4);
            return;
        }
        if ((opd.fKind == OPD_REG16) && (opd.fReg <= 3)) {
            bytes.add(op.fBase | opd.fReg << 4);
            return;
        }
        if ((opd.isReg16(4)) || (opd.isReg16(5))) {        // PUSH IX / POP IY:
            bytes.add(prefixOfPair(opd));                  // второй байт - форма HL той же команды
            bytes.add(op.fBase | 2 << 4);
            return;
        }
        throw new AsmError(stmt.fLine, stmt.fOpcode + ": не пара PUSH/POP '" + opd.fText + "'");
    }

    /** EX DE,HL / EX AF,AF' / EX (SP),HL|IX|IY. */
    private void doEx(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(stmt);
        if (ops.length != 2) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 2 операндов, есть " + ops.length);
        }
        final Operand a = ops[0];
        final Operand b = ops[1];
        if (a.isReg16(1) && b.isReg16(2)) {                // EX DE,HL
            bytes.add(0xEB);
            return;
        }
        if (a.isReg16(6) && b.isReg16(7)) {                // EX AF,AF'
            bytes.add(0x08);
            return;
        }
        if (a.isReg16(7) && b.isReg16(6)) {                // обратный порядок той же пары
            bytes.add(0x08);
            return;
        }
        if (a.isMem(4)) {                                  // EX (SP),pair
            if (b.isReg16(2)) { bytes.add(0xE3); return; }
            if ((b.isReg16(4)) || (b.isReg16(5))) {
                bytes.add(prefixOfPair(b));
                bytes.add(0xE3);
                return;
            }
        }
        throw new AsmError(stmt.fLine, stmt.fOpcode + ": операнд не подходит '"
                + a.fText + ", " + b.fText + "'");
    }

    /** RET без операндов или RET cc. */
    private void doRetCc(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        if (stmt.fArgs.isEmpty()) {
            bytes.add(0xC9);
            return;
        }
        expectArgs(stmt, 1);
        bytes.add(0xC0 | wantCond(operand(stmt.fArgs.get(0), stmt), stmt, "RET") << 3);
    }

    /** JP nn | JP cc,nn | JP (HL)|(IX)|(IY). */
    private void doJp(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(stmt);
        if (ops.length == 2) {
            bytes.add(0xC2 | wantCond(ops[0], stmt, "JP") << 3);
            putWord(bytes, jumpTarget(ops[1], stmt));
            return;
        }
        if (ops.length != 1) {
            throw new AsmError(stmt.fLine, "JP: ждал 1..2 операндов, есть " + ops.length);
        }
        final Operand opd = ops[0];
        if (opd.fKind == OPD_IMM) {
            bytes.add(0xC3);
            putWord(bytes, jumpTarget(opd, stmt));
            return;
        }
        if (opd.fKind == OPD_MEM) {
            if (opd.isMem(2)) {                            // JP (HL)
                bytes.add(0xE9);
                return;
            }
            if ((opd.isMem(6)) || (opd.isMem(7))) {        // JP (IX)/(IY) — без смещения
                if (opd.fExpr != null) {
                    throw new AsmError(stmt.fLine, "JP: не индексный регистр '" + opd.fText + "'");
                }
                bytes.add(prefixOfCell(opd));
                bytes.add(0xE9);
                return;
            }
        }
        throw new AsmError(stmt.fLine, "JP: операнд не подходит '" + opd.fText + "'");
    }

    /** JR цель | JR cc,цель | DJNZ цель; цель - абсолютный адрес, как у дизассемблера. */
    private void doRel(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(stmt);
        final int opcode;
        final int offset;
        if ("DJNZ".equals(stmt.opcodeUpper())) {
            if (ops.length != 1) {
                throw new AsmError(stmt.fLine, "DJNZ: ждал 1 операнда, есть " + ops.length);
            }
            opcode = 0x10;
            offset = relativeOffset(ops[0], stmt);
        } else {
            if (ops.length == 1) {
                opcode = 0x18;
                offset = relativeOffset(ops[0], stmt);
            } else if (ops.length == 2) {
                opcode = 0x20 | wantCond(ops[0], stmt, "JR") << 3;
                offset = relativeOffset(ops[1], stmt);
            } else {
                throw new AsmError(stmt.fLine, "JR: ждал 1..2 операндов, есть " + ops.length);
            }
        }
        bytes.add(opcode);
        bytes.add(offset & 0xFF);
    }

    /** Смещение относительного перехода: цель печатается абсолютным адресом. */
    private int relativeOffset(final @Nullable Operand opd, final @NotNull Stmt stmt) {
        if ((opd == null) || (opd.fKind != OPD_IMM)) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": операнд не подходит '"
                    + ((opd == null) ? "" : opd.fText) + "'");
        }
        final int target = evalAddress(noString(opd.fExpr, stmt), stmt.fLine);
        // Смещение считается от конца команды, как у процессора
        final int offset = target - (fPc + 2);
        // Диапазон контролируется только когда значения уже сошлись:
        // промежуточные раунды подставляют нули и дали бы ложную тревогу.
        if (fStrict && !fUnresolved && ((offset < -128) || (offset > 127))) {
            throw new AsmError(stmt.fLine, "переход за пределы диапазона -128..127: цель "
                    + fmtHex(target) + " из " + fmtHex(fPc));
        }
        return offset;
    }

    /** CALL nn | CALL cc,nn. */
    private void doCall(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        final Operand[] ops = operandsOf(stmt);
        if (ops.length == 1) {
            bytes.add(0xCD);
            putWord(bytes, jumpTarget(ops[0], stmt));
            return;
        }
        if (ops.length == 2) {
            bytes.add(0xC4 | wantCond(ops[0], stmt, "CALL") << 3);
            putWord(bytes, jumpTarget(ops[1], stmt));
            return;
        }
        throw new AsmError(stmt.fLine, "CALL: ждал 1..2 операндов, есть " + ops.length);
    }

    /** RST n: номер 0..7 или адрес вектора, кратный 8 (так его печатает дизассемблер). */
    private void doRst(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        expectArgs(stmt, 1);
        final int value = eval(noString(stmt.fArgs.get(0), stmt), stmt.fLine);
        // номер — 0..7; всё прочее обязано быть адресом из ряда 0, 8, 10h..38h
        final int n;
        if ((value >= 0) && (value <= 7)) {
            n = value;
        } else if ((value > 0) && (value <= 0x38) && ((value & 0x07) == 0)) {
            n = value >> 3;
        } else {
            throw new AsmError(stmt.fLine, "RST: номер вне 0..7: " + value);
        }
        bytes.add(0xC7 | n << 3);
    }

    /** IN A,(n) | OUT (n),A | IN r,(C) | OUT (C),r. */
    private void doPort(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        expectArgs(stmt, 2);
        final Operand a = operand(stmt.fArgs.get(0), stmt);
        final Operand b = operand(stmt.fArgs.get(1), stmt);
        if ("IN".equals(stmt.opcodeUpper())) {
            if (b.isMem(3)) {                              // IN r,(C) - любой 8-битный регистр
                bytes.add(0xED);
                bytes.add(0x40 | wantReg8(a, stmt, "IN") << 3);
                return;
            }
            if (b.isMem(5) && a.isReg8(7)) {               // IN A,(n) - только аккумулятор
                bytes.add(0xDB);
                bytes.add(portNumber(b, stmt));
                return;
            }
        } else {
            if (a.isMem(3)) {                              // OUT (C),r
                bytes.add(0xED);
                bytes.add(0x41 | wantReg8(b, stmt, "OUT") << 3);
                return;
            }
            if (a.isMem(5) && b.isReg8(7)) {               // OUT (n),A
                bytes.add(0xD3);
                bytes.add(portNumber(a, stmt));
                return;
            }
        }
        throw new AsmError(stmt.fLine, stmt.fOpcode + ": операнд не подходит '"
                + a.fText + ", " + b.fText + "'");
    }

    /** Номер порта: строгий байт (-128..255), строки запрещены. */
    private int portNumber(final @NotNull Operand opd, final @NotNull Stmt stmt) {
        return evalByte(noString(opd.fExpr, stmt), stmt.fLine);
    }

    /** CB-сдвиги RLC/RRC/RL/RR/SLA/SRA/SRL. */
    private void doShift(final @NotNull AsmZ80OpTable.Op op, final @NotNull Stmt stmt,
                         final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(stmt);
        if (ops.length != 1) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 1 операнда, есть " + ops.length);
        }
        emitCb(op, stmt, 0, false, ops[0], bytes);
    }

    /** BIT/RES/SET b,<ячейка>. */
    private void doBitOps(final @NotNull AsmZ80OpTable.Op op, final @NotNull Stmt stmt,
                          final @NotNull List<Integer> bytes) {

        final Operand[] ops = operandsOf(stmt);
        if (ops.length != 2) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал 2 операндов, есть " + ops.length);
        }
        final Operand bitOpd = ops[0];
        if (bitOpd.fKind != OPD_IMM) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал номер бита, есть '" + bitOpd.fText + "'");
        }
        final int bit = eval(noString(bitOpd.fExpr, stmt), stmt.fLine);
        if (fStrict && !fUnresolved && ((bit < 0) || (bit > 7))) {
            throw new AsmError(stmt.fLine, "бит вне 0..7: " + bit);
        }
        emitCb(op, stmt, bit, true, ops[1], bytes);
    }

    /**
     * Кодирует CB-команду: код = база | бит&lt;&lt;3 | слот. Слот 6 кодирует
     * (HL), а с префиксом DD/FD — ячейку (IX+d)/(IY+d) со своим смещением.
     */
    private void emitCb(final @NotNull AsmZ80OpTable.Op op, final @NotNull Stmt stmt,
                        final int bit, final boolean hasBit,
                        final @NotNull Operand cell, final @NotNull List<Integer> bytes) {

        int slot = 6;
        if (!cell.isMem(2) && !cell.isMem(6) && !cell.isMem(7)) {
            slot = wantReg8(cell, stmt, stmt.fOpcode);
        }
        final int code = op.fBase | (hasBit ? bit << 3 : 0) | slot;
        if (cell.isMem(6) || cell.isMem(7)) {
            bytes.add(prefixOfCell(cell));
            bytes.add(0xCB);
            bytes.add(displacement(cell, stmt) & 0xFF);
            bytes.add(code);
            return;
        }
        bytes.add(0xCB);
        bytes.add(code);
    }

    /** IM 0/1/2. */
    private void doIm(final @NotNull Stmt stmt, final @NotNull List<Integer> bytes) {
        expectArgs(stmt, 1);
        final int mode = eval(noString(stmt.fArgs.get(0), stmt), stmt.fLine);
        if ((mode < 0) || (mode > 2)) {
            throw new AsmError(stmt.fLine, "IM: режим вне 0..2: " + mode);
        }
        bytes.add(0xED);
        bytes.add((mode == 0) ? 0x46 : (mode == 1) ? 0x56 : 0x5E);
    }

    // -= Операнды =-

    /** Разбирает все операнды строки. */
    @NotNull
    private Operand[] operandsOf(final @NotNull Stmt stmt) {
        final Operand[] result = new Operand[stmt.fArgs.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = operand(stmt.fArgs.get(i), stmt);
        }
        return result;
    }

    /**
     * Разбирает один операнд: регистр, пара, условие, I/R, косвенная ячейка
     * либо выражение. Вид «C» общепартийный: контекст выбирает регистр или условие.
     */
    @NotNull
    private Operand operand(final @Nullable String raw, final @NotNull Stmt stmt) {
        final String token = (raw == null) ? "" : raw.trim();
        if (token.isEmpty()) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": пустой операнд");
        }
        if (token.charAt(0) == '(') {
            return indirect(token, stmt);
        }
        switch (token.toUpperCase()) {
            case "B" : return new Operand(OPD_REG8 , 0, null, token);
            case "C" : return new Operand(OPD_C    , 1, null, token);
            case "D" : return new Operand(OPD_REG8 , 2, null, token);
            case "E" : return new Operand(OPD_REG8 , 3, null, token);
            case "H" : return new Operand(OPD_REG8 , 4, null, token);
            case "L" : return new Operand(OPD_REG8 , 5, null, token);
            case "A" : return new Operand(OPD_REG8 , 7, null, token);
            case "BC": return new Operand(OPD_REG16, 0, null, token);
            case "DE": return new Operand(OPD_REG16, 1, null, token);
            case "HL": return new Operand(OPD_REG16, 2, null, token);
            case "SP": return new Operand(OPD_REG16, 3, null, token);
            case "IX": return new Operand(OPD_REG16, 4, null, token);
            case "IY": return new Operand(OPD_REG16, 5, null, token);
            case "AF": return new Operand(OPD_REG16, 6, null, token);
            case "AF'":return new Operand(OPD_REG16, 7, null, token);
            case "NZ": return new Operand(OPD_COND, 0, null, token);
            case "Z" : return new Operand(OPD_COND, 1, null, token);
            case "NC": return new Operand(OPD_COND, 2, null, token);
            case "PO": return new Operand(OPD_COND, 4, null, token);
            case "PE": return new Operand(OPD_COND, 5, null, token);
            case "P" : return new Operand(OPD_COND, 6, null, token);
            case "M" : return new Operand(OPD_COND, 7, null, token);
            case "I" : return new Operand(OPD_REG_I, 0, null, token);
            case "R" : return new Operand(OPD_REG_R, 0, null, token);
            default  : return new Operand(OPD_IMM  , 0, token, token);
        }
    }

    /**
     * Косвенный операнд: имя внутри скобок задаёт конкретную ячейку,
     * для IX/IY допустимо смещение «+expr»/«-expr», остальное — адрес (nn).
     */
    @NotNull
    private Operand indirect(final @NotNull String token, final @NotNull Stmt stmt) {
        int depth = 0;
        int close = -1;
        for (int i = 0; i < token.length(); i++) {
            final char ch = token.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    close = i;
                    break;
                }
            }
        }
        if (close < 0) {
            throw new AsmError(stmt.fLine, "нет ')' в '" + token + "'");
        }
        final String tail = token.substring(close + 1).trim();
        if (!tail.isEmpty()) {
            throw new AsmError(stmt.fLine, "мусор после закрывающей скобки '" + token + "'");
        }
        final String inner = token.substring(1, close).trim();
        int nameEnd = 0;
        while ((nameEnd < inner.length())
               && (Character.isLetterOrDigit(inner.charAt(nameEnd)) || (inner.charAt(nameEnd) == '\''))) {
            nameEnd++;
        }
        final String name = inner.substring(0, nameEnd).toUpperCase();
        switch (name) {
            case "BC": return new Operand(OPD_MEM, 0, null, token);
            case "DE": return new Operand(OPD_MEM, 1, null, token);
            case "HL": return new Operand(OPD_MEM, 2, null, token);
            case "C" : return new Operand(OPD_MEM, 3, null, token);
            case "SP": return new Operand(OPD_MEM, 4, null, token);
            case "IX":
            case "IY": {
                final String rest = inner.substring(nameEnd).trim();
                if (rest.isEmpty()) {
                    return new Operand(OPD_MEM, "IX".equals(name) ? 6 : 7, null, token);
                }
                final char sign = rest.charAt(0);
                if ((sign != '+') && (sign != '-')) {
                    throw new AsmError(stmt.fLine, "некосвенная ячейка '" + token + "'");
                }
                // Ведущий плюс снимается: выражения понимают унарный минус,
                // а не плюс; минус сохраняется знак-носителем.
                final String magnitude = rest.substring(1).trim();
                return new Operand(OPD_MEM, "IX".equals(name) ? 6 : 7,
                                   (sign == '-') ? "-" + magnitude : magnitude, token);
            }
            default:
                return new Operand(OPD_MEM, 5, inner, token);
        }
    }

    private int wantReg8(final @Nullable Operand opd, final @NotNull Stmt stmt, final @NotNull String what) {
        if (opd != null) {
            if (opd.fKind == OPD_REG8) {
                return opd.fReg;
            }
            if (opd.fKind == OPD_C) {
                return 1;
            }
        }
        throw new AsmError(stmt.fLine, what + ": не 8-битный регистр '"
                + ((opd == null) ? "" : opd.fText) + "'");
    }

    private int wantCond(final @Nullable Operand opd, final @NotNull Stmt stmt, final @NotNull String what) {
        if (opd != null) {
            if (opd.fKind == OPD_COND) {
                return opd.fReg;
            }
            if (opd.fKind == OPD_C) {
                return 3;
            }
        }
        throw new AsmError(stmt.fLine, what + ": не условие '"
                + ((opd == null) ? "" : opd.fText) + "'");
    }

    /**
     * Смещение (IX+d)/(IY+d): знаковый байт -128..127. Диапазон контролируется
     * только когда значения уже сошлись: промежуточные раунды подставляют нули,
     * и ложная тревога по ещё не определённым именам не нужна.
     */
    private int displacement(final @NotNull Operand opd, final @NotNull Stmt stmt) {
        if (opd.fExpr == null) {
            return 0;                                   // (IX)
        }
        final int value = eval(opd.fExpr, stmt.fLine);
        if (fStrict && !fUnresolved && ((value < -128) || (value > 127))) {
            throw new AsmError(stmt.fLine, "смещение вне диапазона -128..127: " + value);
        }
        return value;
    }

    private static int prefixOfCell(final @NotNull Operand opd) {
        return (opd.fReg == 6) ? 0xDD : 0xFD;
    }

    private static int prefixOfPair(final @NotNull Operand opd) {
        return (opd.fReg == 4) ? 0xDD : 0xFD;
    }

    /** Адрес из косвенного (nn): строгие границы 0..FFFF, строки запрещены. */
    private int memAddress(final @NotNull Operand opd, final @NotNull Stmt stmt) {
        return evalAddress(noString(opd.fExpr, stmt), stmt.fLine);
    }

    /** Цель перехода/вызова: адрес 0..FFFF, строки запрещены. */
    private int jumpTarget(final @NotNull Operand opd, final @NotNull Stmt stmt) {
        if (opd.fKind != OPD_IMM) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": операнд не подходит '" + opd.fText + "'");
        }
        return evalAddress(noString(opd.fExpr, stmt), stmt.fLine);
    }

    /**
     * Строковый литерал в операнде команды запрещён: в {@code DB} это строка,
     * а в адресе/порте/номере вектора он молча превратился бы в код символа.
     */
    @NotNull
    private String noString(final @Nullable String operand, final @NotNull Stmt stmt) {
        if ((operand != null) && !operand.isEmpty()) {
            final char head = operand.charAt(0);
            if ((head == '\'') || (head == '\"')) {
                throw new AsmError(stmt.fLine, "строка в операнде " + stmt.fOpcode);
            }
        }
        return (operand == null) ? "" : operand;
    }

    private void expectArgs(final @NotNull Stmt stmt, final int count) {
        if (stmt.fArgs.size() != count) {
            throw new AsmError(stmt.fLine, stmt.fOpcode + ": ждал " + count
                    + " операндов, есть " + stmt.fArgs.size());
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
            fErrors      = errors    ;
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

