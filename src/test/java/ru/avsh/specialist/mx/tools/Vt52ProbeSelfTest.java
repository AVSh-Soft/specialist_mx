package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Самопроверка сборки пробника «Поведение экранных кодов VT52 в DSP3»
 * ({@code src/test/resources/tools/vt52tst/VT52TST.ASM}) и выгрузка готового
 * {@code VT52TST.COM} для живого прогона в эмуляторе.
 *
 * <h2>Назначение</h2>
 * <p>Пробник измеряет курсор и кадр глазами: он не может спросить у драйвера, куда
 * встал курсор, поэтому единственная автоматическая проверка - что собранный текст
 * делает именно те замеры, которые задуманы. Проверяются свойства, в которых опечатка
 * обесценивает измерение молча: побайтовая верность таблиц последовательностей (перепутанная
 * буква в {@code ESC Y} дала бы замер совсем другого кода), адрес загрузки и размер образа
 * (выше {@code 0C000h} лежит CCP, и программа там запустилась бы с искажением), калибровочные
 * пары T0 (по ним читаются все остальные ячейки), ширина кадра (всё, что длиннее режима,
 * переносится и выглядит сдвигом курсора), отсутствие {@code HLT} (в этом эмуляторе она
 * открывает окно отладчика вместо ожидания) и отсутствие обращений к RAMFOS (её таблица
 * лежит в перекрытом драйвером окне {@code 0FFC0h..0FFDFh}, вызов уводит в мусор).</p>
 * <p>Мнемонику {@code HLT} в собранном образе искать нельзя: её код {@code 76h} совпадает
 * с операндом {@code MVI H,n} и с сотнями данных, поэтому запрет проверяется по исходнику.
 * То же касается координат RAMFOS: разбор идёт по шестнадцатеричным литералам и по
 * сокращениям {@code C<xx>}/{@code T<xx>} в коде, без комментариев и строковых литералов.</p>
 *
 * <h2>Как запускать</h2>
 * <p>Сначала {@code bash .gigacode/tmp/build.sh} и {@code bash .gigacode/tmp/testbuild.sh}
 * (второй скрипт не пересобирает {@code src/main}), затем из каталога проекта:</p>
 * <pre>bash .gigacode/tmp/runmain.sh ru.avsh.specialist.mx.tools.Vt52ProbeSelfTest</pre>
 * <p>Итоговая строка - {@code passed=N failed=0}; ненулевой счётчик ошибок даёт код возврата 1,
 * так что прогон годится как шаг сборки.</p>
 *
 * <h2>Что не покрывает</h2>
 * <p>Ничего из поведения экрана. Ни один из замеров не исполняется: без {@code SpecialistMX}
 * нет ни DSP3, ни ROM RAMFOS, ни курсора, поэтому «{@code ESC A} теряет колонку» или
 * «{@code ESC J} начинается со следующей строки» здесь непроверяемы в принципе - это живой
 * прогон владельца. Здесь проверяются только байты, адреса и структура исходника; корректность
 * выбора проверок, читаемость формулировок и достаточность бюджета опроса {@code ESC Z}
 * остаются на глаз оператора. Живой прогон отдельно покажет, конечен ли бюджет
 * ({@code ZOUTER*ZINNER}) при том, что ответ ROM не приходит вовсе.</p>
 *
 * @author GigaCode
 */
public final class Vt52ProbeSelfTest {
    /** Исходник пробника; читается из дерева ресурсов, а не из classpath. */
    private static final Path SOURCE      = Paths.get("src/test/resources/tools/vt52tst/VT52TST.ASM");
    /**
     * Кодировка исходника - KOI8-R, как у всех исходников, которые транслируются для машины:
     * строки вывода печатаются на экран «Специалиста», а его матрица в РУС-раскладке ждёт
     * именно кодов KOI8-R. Та же кодировка задаёт байты строковых литералов при трансляции.
     */
    private static final Charset SOURCE_CHARSET = Charset.forName("KOI8-R");
    /** Куда выгружается собранный бинарь для живого прогона. */
    private static final Path DELIVERABLE = Paths.get(".tmp/VT52TST.COM");

    /** Адрес загрузки .COM: от него считаются все метки исходника. */
    private static final int ORG = 0x0100;
    /**
     * Верхняя граница образа: транзитная зона CP/M кончается там, где размещён CCP.
     * В этой сборке ступень boot2.2 собирается с {@code ORG 0C000h}, а биос V1.6
     * передаёт управление командному интерпретатору по {@code ccpcmd EQU 0C407h}, то
     * есть страница 0C000h занята им и транзитной программе там быть нельзя.
     */
    private static final int PROGRAM_TOP = 0xC000;

    /** Код ESC на проводе. */
    private static final int ESC   = 0x1B;
    /** Код DEL: в режиме 64 драйвер подменяет его служебным кодом, в 80 пропускает в ROM. */
    private static final int DEL   = 0x7F;
    /** Terminator последовательности: печатает prdstr, а не функция 9. */
    private static final int END_  = 0x00;
    /** Байт '$': на нём функция 9 обрывает строку, в таблицах его быть не может. */
    private static final int DOLLAR = 0x24;

    /** Ширина кадра в режиме по умолчанию. */
    private static final int COLS64 = 64;
    /** Максимальная ширина кадра: больше двух значений программа не поддерживает. */
    private static final int COLS80 = 80;
    /** Строк кадра: нижняя граница замера T4 и T9. */
    private static final int ROWS  = 25;
    /** Смещение аргументов ESC Y: клетка 0 отдаётся как 20h. */
    private static final int YBASE = 0x20;
    /** Точка входа BDOS. */
    private static final int BDOS  = 0x0005;

    /** Калибровочные пары T0: (строка, колонка), отсчёт с нуля. */
    private static final int[][] CALIBRATION = {{0, 0}, {1, 1}, {3, 5}, {10, 20}, {24, 63}};

    /** Таблицы последовательностей и их ожидаемые байты без terminator. */
    private static final String[] SEQ_NAMES = {
        "sUp", "sDown", "sRight", "sLeft", "sClear", "sHome", "sLineDown",
        "sLineUp", "sClrBlw", "sClrLn", "sIdent", "sUnknown", "sDel", "sYfix",
        "sScrS", "sScrT",
    };
    /** Буквы кода VT52 для таблиц выше; у sDel кода VT52 нет - там сам DEL. */
    private static final int[] SEQ_LETTERS = {
        0x41, 0x42, 0x43, 0x44, 0x45, 0x48, 0x46,
        0x4D, 0x4A, 0x4B, 0x5A, 0x50, DEL, 0x59, 0x53, 0x54,
    };

    /** Процедуры проверок: по ним считается покрытие паузами и наличие каждого замера. */
    private static final String[] CHECKS = {
        "tGrid", "tRuler", "tCheckUp", "tTopEdge", "tBottom",
        "tErase", "tClearScr", "tForeign", "tDelete", "tFrame", "tScrolls",
    };

    /** Метка процедуры паузы - её вызовов должно хватить на все проверки. */
    private static final String PAUSE_LABEL = "pauseKey";

    /** Зарезервированные сокращения RAMFOS: ровно две шестнадцатеричные цифры после C/T. */
    private static final Pattern RAMFOS_SHORT = Pattern.compile("\\b[CT][0-9A-Fa-f]{2}\\b");
    /** Шестнадцатеричный литерал исходника. */
    private static final Pattern HEX_LITERAL  = Pattern.compile("\\b[0-9A-Fa-f]+[hH](?![0-9A-Za-z])");
    /** Вызов процедуры паузы. */
    private static final Pattern PAUSE_CALL   = Pattern.compile("\\bCALL\\s+" + PAUSE_LABEL + "\\b",
                                                                Pattern.CASE_INSENSITIVE);
    /**
     * Вызов процедуры проверки из диспетчера. Пауза обязана стоять сразу за ним:
     * процедура возвращается с уже готовым кадром, а следующая проверка начинается
     * с очистки экрана, и без паузы кадр только мелькает.
     */
    private static final Pattern CHECK_CALL   = Pattern.compile("^\\s*CALL\\s+(t[0-9A-Za-z]+)\\b");
    /** Процедура проверки: метка на t в первой колонке - по ним считается покрытие паузами. */
    private static final Pattern CHECK_PROC   = Pattern.compile("^t[0-9A-Za-z]*:", Pattern.MULTILINE);
    /** Мнемоника HLT: ищется в коде, а не в образе - её код 76h неразличим с данными. */
    private static final Pattern HLT_MNEMONIC = Pattern.compile("\\bhlt\\b", Pattern.CASE_INSENSITIVE);
    /**
     * Печать подсказки проверки: загрузка адреса строки {@code msgT0..msgT9b} или
     * {@code msgZStart} в DE. Сверяемая метка {@code msgTag} и вступительные строки
     * сюда не попадают: у них свои требования к экрану.
     */
    private static final Pattern HINT_PRINT = Pattern.compile("^\\s*LXI\\s+D\\s*,\\s*(msgT[0-9][0-9A-Za-z]*|msgZStart)\\b");
    /** Очистка кадра и возврат домой. */
    private static final Pattern NEW_FRAME_CALL = Pattern.compile("\\bCALL\\s+newFrame\\b", Pattern.CASE_INSENSITIVE);
    /**
     * Чем кадр приводится в известное состояние: новый кадр, подготовка кадра T5
     * с цифрами, разметка строк T10 или ESC E напрямую. Два последних вызывают
     * {@code newFrame} первыми операциями, поэтому считаются очисткой.
     */
    private static final Pattern FRAME_CLEAN  = Pattern.compile("\\bCALL\\s+(newFrame|eraseSetup|scrSetup)\\b"
                                                                + "|\\bLXI\\s+D\\s*,\\s*sClear\\b",
                                                                Pattern.CASE_INSENSITIVE);
    /** Любой вывод, двигающий курсор: он и испортит кадр, если встал до очистки. */
    private static final Pattern SCREEN_TOUCH = Pattern.compile("\\bCALL\\s+(putc|prints|prdstr|digUnits|digTens"
                                                                + "|hBorder|locate|fCode)\\b",
                                                                Pattern.CASE_INSENSITIVE);
    /**
     * Вывод замера - то, что оператор читает с кадра. Печать подсказки ({@code prints}) сюда
     * не входит: подсказка стоит на очищенном экране и паузы перед следующей очисткой просит
     * только тогда, когда под ней уже лежит замер. Печатающая {@code prints} не-подсказка
     * считается отдельно - см. {@link #isTextPrint(String[], int, int)}.
     */
    private static final Pattern MEASURE_OUT  = Pattern.compile("\\bCALL\\s+(putc|prdstr|prddec|prthex|fCode|nl"
                                                                + "|frame|hBorder|digUnits|digTens|pollAnswer)\\b",
                                                                Pattern.CASE_INSENSITIVE);
    /** Печать строки из DE: подсказка это или замер, решает метка в предыдущей команде. */
    private static final Pattern PRINTS_CALL  = Pattern.compile("\\bCALL\\s+prints\\b", Pattern.CASE_INSENSITIVE);
    /** Разделитель секций исходника: им заканчивается тело проверки. */
    private static final String SECTION_HEAD  = ";---";
    /**
     * Чем кадр приводится в известное состояние, а значит и чем он может быть потерян до того,
     * как оператор его увидел: {@code newFrame}, подготовка кадра T5 или T10 и прямая отправка
     * очистки {@code LXI D,sClear}. Последняя попала сюда после прогона 2026-12-17: в T6 ею
     * стирали только что напечатанный образец, и оператор успевал увидеть только мелькнувший
     * текст - измеряемый код проверки от этого не переставал быть измеряемым кодом, но кадр с
     * результатом всё равно требовалось держать паузой.
     */
    private static final Pattern FRAME_RESET  = Pattern.compile("\\bCALL\\s+(newFrame|eraseSetup|scrSetup)\\b"
                                                                + "|\\bLXI\\s+D\\s*,\\s*sClear\\b",
                                                                Pattern.CASE_INSENSITIVE);
    /** Отметка ассемблера о повторной записи адреса. */
    private static final String OVERWRITE_MARK = "перезапись";
    /** Строковый литерал исходника: он и есть строка экрана. */
    private static final Pattern STRING_LITERAL = Pattern.compile("'([^']*)'");
    /** Литералы не длиннее этого - одиночные символы кода ({@code 'X'}, {@code '$'}), не текст. */
    private static final int CHAR_LITERAL_MAX = 2;
    /** Предельная ширина печатаемой строки: кадр в худшем режиме - {@code COLS64} колонок. */
    private static final int MAX_TEXT_WIDTH    = COLS64 - 5;

    private static int fPassed = 0;
    private static int fFailed = 0;

    /**
     * Конструктор не используется: класс запускается методом main.
     */
    private Vt52ProbeSelfTest() {
        //
    }

    /**
     * Вся последовательность проверок пробника: общая для main() и прогона под JUnit.
     *
     * @throws IOException если исходник или образ не читаются
     */
    private static void runChecks() throws IOException {
        final String source = Asm8080.readSource(Files.readAllBytes(SOURCE), SOURCE_CHARSET, SOURCE.toString());
        final Asm8080.Result result = Asm8080.assemble(source, SOURCE_CHARSET);

        if (!result.isOk()) {
            check(false, "исходник транслируется без ошибок");
            dumpErrors(result.getErrors());
            // Без образа сверяются только текстовые правила: байтовые проверки
            // помечаются пропуском, чтобы итог не выглядел зелёным на несобранном исходнике.
            for (final String skipped : new String[]{"адрес загрузки и размер образа", "листинг",
                                                     "константы кода и кадра", "таблицы последовательностей",
                                                     "калибровочные пары T0", "путь выхода"}) {
                skip(skipped);
            }
            checkTextualRules(source);
            return;
        }
        check(true, "исходник транслируется без ошибок");

        final byte[] image = result.getImage();
        check((image.length > 0) && (result.getOrigin() == ORG),
              String.format("образ начинается с адреса загрузки %04Xh (факт %04Xh, %d байт)",
                            ORG, result.getOrigin(), image.length));
        check((ORG + image.length) <= PROGRAM_TOP,
              String.format("образ (%d байт) умещается ниже %04Xh - там CCP", image.length, PROGRAM_TOP));
        checkListing(result.getListing());

        final Map<String,Integer> sym = result.getSymbols();
        checkConstants(sym);
        checkColumns(sym, image);
        checkSequences(sym, image, source);
        checkCalibration(sym, image);
        checkExitPath(image);
        checkTextualRules(source);

        // Проверенный бинарь выгружается для живого прогона: приёмка пробника - прогон
        // в эмуляторе под DSP3, где и видно фактическое поведение кодов.
        save(image);
    }

    /**
     * Точка входа CLI: прогон проверок и итоговый протокол.
     *
     * @param args не используются
     * @throws IOException если исходник или образ не читаются
     */
    public static void main(final String[] args) throws IOException {
        runChecks();
        finish();
    }

    /**
     * Прогон под JUnit: те же проверки, любая неудача даёт AssertionError.
     *
     * @throws IOException если исходник или образ не читаются
     */
    @Test
    void selfChecksPass() throws IOException {
        runChecks();
        assertEquals(0, fFailed);
    }

    /**
     * Константы исходника должны значить то, что о них сказано: байты кода и границы
     * кадра расходятся молча, а по ним читаются все экранные замеры.
     */
    private static void checkConstants(final @NotNull Map<String,Integer> sym) {
        checkEquals(sym, "bdos", BDOS, "точка входа BDOS");
        checkEquals(sym, "CMD_CONIN", 1, "функция чтения клавиши с ожиданием");
        checkEquals(sym, "CMD_CONOUT", 2, "функция вывода символа");
        checkEquals(sym, "CMD_PSTRING", 9, "функция печати строки");
        checkEquals(sym, "CMD_CONST", 11, "функция признака «клавиша нажата»");
        checkEquals(sym, "YBASE", YBASE, "смещение аргументов ESC Y");
        checkEquals(sym, "DELCH", DEL, "код DEL");
        checkEquals(sym, "ROWS", ROWS, "строк кадра");
        checkEquals(sym, "COLS64", COLS64, "ширина режима 64");
        checkEquals(sym, "COLS80", COLS80, "ширина режима 80");

        final Integer downTo = sym.get("DOWNTO");
        final Integer rows   = sym.get("ROWS");
        check((downTo != null) && (rows != null) && (downTo > rows),
              String.format("посылках ESC B в T4 (%s) заведомо больше строк кадра (%s)", downTo, rows));

        // Бюджет опроса ESC Z обязан быть конечным: цикл без границ зависает, а HLT
        // в этом эмуляторе открывает окно отладчика вместо ожидания.
        final Integer outer = sym.get("ZOUTER");
        final Integer inner = sym.get("ZINNER");
        final long budget = ((outer == null) || (inner == null)) ? -1 : (long) outer.intValue() * inner.intValue();
        check((budget >= 10_000) && (budget <= 200_000),
              String.format("бюджет опроса ESC Z конечен и измеряем: %s x %s = %s попыток", outer, inner, budget));
    }

    /**
     * Ячейка ширины и таблица максимумов режима: колонок ровно два значения, и по
     * умолчанию - 64. Если ширина уедет, линейка T1 и рамка T9 перенесутся на строку
     * раньше края, и кадр будет прочитан как сдвиг курсора.
     */
    private static void checkColumns(final @NotNull Map<String,Integer> sym, final byte @NotNull [] image) {
        final Integer cols = sym.get("cols");
        check((cols != null) && inImage(cols, image.length) && (u8(image, cols) == COLS64),
              String.format("ячейка ширины cols изначально равна %d (факт %s)", COLS64, cellAt(cols, image)));
        final Integer maxima = sym.get("colMax");
        final Integer end    = sym.get("colMaxEnd");
        if ((maxima == null) || (end == null) || (end - maxima != 2)) {
            check(false, String.format("таблица максимумов режима - ровно две ширины (факт %s)", extent(maxima, end)));
            return;
        }
        final int low  = u8(image, maxima);
        final int high = u8(image, maxima + 1);
        check((low == COLS64) && (high == COLS80),
              String.format("программа выбирает ширину из {%d, %d}, другого быть не может", low, high));
        // Порядок ячеек важен: cols обязана стоять рядом со своей таблицей, иначе
        // «сменить ширину» и «текущая ширина» разъедутся разными участками данных.
        check((cols != null) && Math.abs(cols - maxima) <= 3,
              String.format("ячейка cols (%s) стоит рядом с таблицей максимумов (%s)", hex(cols), hex(maxima)));
    }

    /**
     * Побайтовая сверка таблиц последовательностей: буква в мнемонике VT52 - это байт
     * на проводе, и самопроверка обязана заметить подмену до прогона. Байты берутся из
     * собранного образа по карте символов, а не из текста исходника.
     */
    private static void checkSequences(final @NotNull Map<String,Integer> sym, final byte @NotNull [] image,
                                       final @NotNull String source) {
        final String code = stripLiterals(stripComments(source));
        for (int i = 0; i < SEQ_NAMES.length; i++) {
            final String name   = SEQ_NAMES[i];
            final int    letter = SEQ_LETTERS[i];
            final Integer at    = sym.get(name);
            if ((at == null) || !inImage(at, image.length)) {
                check(false, String.format("таблица %s отсутствует в образе", name));
                continue;
            }
            final boolean escCode = (letter != DEL);
            final int[] expect = escCode ? new int[]{ESC, letter} : new int[]{DEL};
            if (!equalsAt(image, at, expect)) {
                check(false, String.format("%s: байты %s, ожидалось %s", name, dump(image, at, expect.length),
                                           hex(expect)));
                continue;
            }
            final int term = at + expect.length;
            check(inImage(term, image.length) && (u8(image, term) == END_),
                  String.format("%s = %s, terminator 00h на месте", name, hex(expect)));
            // Строковый ограничитель внутри таблицы стоил бы молчаливого обрыва печати:
            // печатающая строки функция 9 обрывается на '$'.
            boolean clean = true;
            for (int k = 0; k < expect.length; k++) {
                if (u8(image, at + k) == DOLLAR) {
                    clean = false;
                }
            }
            check(clean, name + ": в байтах кода нет '$' - побайтная печать не оборвётся");
            // Таблица, которую никто не печатает, проверяет саму себя, а не экран.
            final int uses = countOccurrences(code, Pattern.compile("\\b" + name + "\\b"));
            check(uses >= 2, String.format("%s вызывается из проверок (записей %d: метка + рассылка)", name, uses));
        }
    }

    /**
     * Калибровочные пары T0: ими задаётся нуль отсчёта, и сдвиг любой пары сделал бы
     * все последующие чтения координат неверными.
     */
    private static void checkCalibration(final @NotNull Map<String,Integer> sym, final byte @NotNull [] image) {
        final Integer at   = sym.get("gridTab");
        final Integer end  = sym.get("gridEnd");
        final Integer want = sym.get("GRIDN");
        if ((at == null) || (end == null)) {
            check(false, "таблица калибровочных пар найдена");
            return;
        }
        check(((want != null) && (want == CALIBRATION.length)) && ((end - at) == 2 * CALIBRATION.length),
              String.format("калибровочных пар ровно %d (GRIDN=%s, длина таблицы %d байт)",
                            CALIBRATION.length, want, end - at));
        boolean same = (end - at) == 2 * CALIBRATION.length;
        for (int i = 0; same && (i < CALIBRATION.length); i++) {
            same = (u8(image, at + 2 * i) == CALIBRATION[i][0]) && (u8(image, at + 2 * i + 1) == CALIBRATION[i][1]);
        }
        check(same, String.format("парам T0 верят: %s", calibrationDump(at, image)));
    }

    /**
     * Выход пробника - переход на 0000h («тёплый» старт), а не возврат в CCP: стек
     * программы собственный, и {@code RET} сорвал бы чужий стек. Пара {@code LXI H,0 / PCHL}
     * встречается дважды: штатный конец и досрочный выход по Q.
     */
    private static void checkExitPath(final byte @NotNull [] image) {
        final byte[] pair = {0x21, 0x00, 0x00, (byte) 0xE9};
        final int hits = countSequence(image, pair);
        check(hits >= 2, String.format("выход переходом на 0000h (LXI H,0 / PCHL) - мест %d", hits));
    }

    /**
     * Правила, которые проверяются по тексту исходника: {@code HLT} и адреса RAMFOS
     * нельзя надёжно найти в образе, поэтому разбор идёт по исходнику без комментариев
     * и строковых литералов.
     */
    private static void checkTextualRules(final @NotNull String source) {
        checkNoHlt(source);
        checkNoRamfos(source);
        checkPauseCoverage(source);
        checkScreenDiscipline(source);
        checkExperimentPauses(source);
        checkScreenMap(source);
        checkLiteralWidth(source);
    }

    /**
     * Внутри проверки пауза обязана стоять перед каждой очисткой кадра, на котором уже
     * напечатан замер: иначе результат опыта промелькнёт под следующей подсказкой. Так
     * выглядел прогон V1.4 в T2: точку и решётку видно доли секунды, потому что после
     * первого опыта сразу шёл {@code newFrame}. Очистка под подсказку паузы не требует -
     * перед ней замера на экране нет. Границы тела проверки - разделители секций:
     * внутренние метки вида {@code gridLoop:} тело не заканчивают.
     */
    private static void checkExperimentPauses(final @NotNull String source) {
        final String[] code = stripLiterals(stripComments(source)).split("\r?\n");
        final String[] raw = source.split("\r?\n");
        final StringBuilder bare = new StringBuilder();
        int gates = 0;
        for (final String name : CHECKS) {
            final int at = indexOfProcedure(code, name);
            if (at < 0) {
                continue;
            }
            int end = code.length;
            for (int i = at + 1; i < raw.length; i++) {
                if (raw[i].startsWith(SECTION_HEAD)) {
                    end = i;
                    break;
                }
            }
            boolean measured = false;
            for (int i = at; i < end; i++) {
                if (FRAME_RESET.matcher(code[i]).find()) {
                    if (measured) {
                        gates++;
                        int prev = i - 1;
                        while ((prev > at) && code[prev].trim().isEmpty()) {
                            prev--;
                        }
                        if (!PAUSE_CALL.matcher(code[prev]).find()) {
                            if (bare.length() > 0) {
                                bare.append(", ");
                            }
                            bare.append(name).append(":").append(i + 1);
                        }
                    }
                    measured = false;
                } else if (MEASURE_OUT.matcher(code[i]).find() || isTextPrint(code, at, i)) {
                    measured = true;
                }
            }
        }
        check((gates > 0) && (bare.length() == 0),
              String.format("перед очисткой кадра с замером стоит пауза (очисток после замера %d, без паузы: %s)",
                            gates, bare.length() == 0 ? "-" : bare));
    }

    /**
     * Печать текста, которая и есть замер: {@code CALL prints} после загрузки в DE чего угодно,
     * кроме подсказки {@code msgT..}. Подсказка печатается на пустом кадре и результата не
     * содержит, а всё остальное оператор читает с экрана - прогон 2026-12-17 показал образец
     * текста, стёртый следующей же очисткой до паузы.
     */
    private static boolean isTextPrint(final @NotNull String[] code, final int from, final int at) {
        if (!PRINTS_CALL.matcher(code[at]).find()) {
            return false;
        }
        for (int i = at - 1; i >= from; i--) {
            if (!code[i].trim().isEmpty()) {
                return !HINT_PRINT.matcher(code[i]).find();
            }
        }
        return true;
    }

    /**
     * Экранов у проверки ровно на один больше, чем пауз в её теле: последний кадр держит
     * пауза диспетчера. Отсюда правило - тело паузой заканчиваться не должно, иначе появляется
     * мёртвое нажатие: кадр стоит, клавиша съедена, видимого ничего не меняется (так T5
     * показывала три кадра на четыре нажатия). По тем же подсчётам печатается и карта экранов
     * прогона - чтобы её не пересчитывали руками перед прогоном.
     */
    private static void checkScreenMap(final @NotNull String source) {
        final String[] code = stripLiterals(stripComments(source)).split("\r?\n");
        final String[] raw = source.split("\r?\n");
        final StringBuilder map = new StringBuilder();
        final StringBuilder tails = new StringBuilder();
        int screen = 1;
        int known = 0;
        for (int c = 0; c < CHECKS.length; c++) {
            final String name = CHECKS[c];
            final int at = indexOfProcedure(code, name);
            if (at < 0) {
                continue;
            }
            known++;
            int end = code.length;
            for (int i = at + 1; i < raw.length; i++) {
                if (raw[i].startsWith(SECTION_HEAD)) {
                    end = i;
                    break;
                }
            }
            int pauses = 0;
            int last = at;
            for (int i = at; i < end; i++) {
                if (code[i].trim().isEmpty()) {
                    continue;
                }
                last = i;
                if (PAUSE_CALL.matcher(code[i]).find()) {
                    pauses++;
                }
            }
            if (PAUSE_CALL.matcher(code[last]).find()) {
                if (tails.length() > 0) {
                    tails.append(", ");
                }
                tails.append(name).append(":").append(last + 1);
            }
            final int first = screen;
            screen += pauses + 1;
            if (map.length() > 0) {
                map.append(", ");
            }
            map.append("T").append(c).append(" ").append(first).append("..").append(screen - 1);
        }
        check(tails.length() == 0,
              String.format("тело проверки не заканчивается паузой - кадр держит пауза диспетчера "
                            + "(с хвостовой паузой: %s)", tails.length() == 0 ? "-" : tails));
        check(known == CHECKS.length,
              String.format("карта экранов прогона: %s (всего %d)", map, screen - 1));
    }

    /**
     * Печатаемая строка обязана влезать в кадр худшего режима: в 64 колонки вывод за краем
     * переносится, и кадр съезжает - ровно тот дефект, из-за которого первые прогоны
     * оказались нечитаемыми. Считается длина каждого литерала: подсказки набираются по
     * одной строке на {@code DB}, так что литерал и есть строка экрана.
     */
    private static void checkLiteralWidth(final @NotNull String source) {
        int widest = 0;
        String widestText = "-";
        final Matcher literal = STRING_LITERAL.matcher(stripComments(source));
        while (literal.find()) {
            final String text = literal.group(1);
            if (text.length() <= CHAR_LITERAL_MAX) {
                continue;                       // одиночный символ кода: 'X', '$', '#'
            }
            final int width = text.endsWith("$") ? text.length() - 1 : text.length();
            if (width > widest) {
                widest = width;
                widestText = text;
            }
        }
        check(widest <= MAX_TEXT_WIDTH,
              String.format("печатные строки влезают в %d колонок: длиннейшая %d симв. (%s)",
                            COLS64, widest, widestText));
    }

    /**
     * {@code HLT} запрещена конструктивно: в этом эмуляторе она открывает окно отладчика,
     * и пробник встал бы посреди замера. Код {@code 76h} в образе неразличим с операндами
     * {@code MVI H,n} и данными, поэтому ищется мнемоника в коде.
     */
    private static void checkNoHlt(final @NotNull String source) {
        final int hits = countOccurrences(stripLiterals(stripComments(source)), HLT_MNEMONIC);
        check(hits == 0, String.format("мнемоника HLT в коде не встречается (строк-попаданий %d)", hits));
    }

    /**
     * Обращений к RAMFOS быть не может: её таблица служебных вызовов лежит в окне обмена
     * страницами {@code 0FFC0h..0FFDFh}, перекрытом драйвером DSP, и вызов уводит в чужой
     * код. Разрешён единственный вход ОС - BDOS ({@code CALL 0005h}).
     */
    private static void checkNoRamfos(final @NotNull String source) {
        final String code = stripLiterals(stripComments(source));
        int ranges = 0;
        for (final String line : code.split("\r?\n")) {
            final Matcher m = HEX_LITERAL.matcher(line);
            while (m.find()) {
                final String digits = m.group().substring(0, m.group().length() - 1);
                if (digits.length() > 8) {
                    // Длиннее - не адрес памяти, а записанное в исходнике значение;
                    // окно RAMFOS трёхзначное по старшим разрядам, туда такое не попадает.
                    continue;
                }
                final long v = Long.parseLong(digits, 16);
                if (((v >= 0xC800) && (v <= 0xC8FF)) || ((v >= 0xF800) && (v <= 0xF8FF))) {
                    System.out.println("  ОШИБКА: обращение к окну RAMFOS: " + line.trim());
                    ranges++;
                }
            }
        }
        check(ranges == 0, String.format("адресов 0C8xx/0F8xx в коде нет (попаданий %d)", ranges));

        final Matcher shortForm = RAMFOS_SHORT.matcher(code);
        int shorts = 0;
        while (shortForm.find()) {
            System.out.println("  ОШИБКА: сокращение RAMFOS '" + shortForm.group() + "' в строке "
                                       + lineOf(source, shortForm.start()));
            shorts++;
        }
        check(shorts == 0, String.format("сокращений C<xx>/T<xx> в коде нет (попаданий %d)", shorts));

        final int rst = countOccurrences(code, Pattern.compile("\\bRST\\b", Pattern.CASE_INSENSITIVE));
        check(rst == 0, String.format("вызовов RST нет (попаданий %d)", rst));

        // Функция 6 в этой сборке SGcpm 1.4 при E=0FFh отдаёт код символа, а не признак
        // готовности, поэтому «ответа нет» по ней неотличимо от «ответ есть».
        final int rawio = countOccurrences(code, Pattern.compile("\\bMVI\\s+C\\s*,\\s*6\\b", Pattern.CASE_INSENSITIVE));
        check(rawio == 0, String.format("функцией 6 BDOS пробник не пользуется (попаданий %d)", rawio));
    }

    /**
     * Каждая проверка обязана заканчиваться паузой: без неё кадр следующей проверки
     * накрыл бы предыдущий, и оператор прочитал бы не тот замер. Живой прогон
     * 2026-12-17 показал обратный дефект того же места: пауза стояла после подсказки,
     * а измеренный кадр возвращался из процедуры без паузы и промелькивал под
     * следующей подсказкой - поэтому проверяется не число вызовов, а то, что пауза
     * стоит сразу за каждым вызовом проверки.
     */
    private static void checkPauseCoverage(final @NotNull String source) {
        final String code = stripLiterals(stripComments(source));
        final int procs = countOccurrences(code, CHECK_PROC);
        final int calls = countOccurrences(code, PAUSE_CALL);
        check(calls >= procs, String.format("пауза есть не реже проверки: вызовов %d, процедур проверок %d",
                                            calls, procs));
        final StringBuilder missing = new StringBuilder();
        for (final String name : CHECKS) {
            if (!Pattern.compile("^" + name + "\\b", Pattern.MULTILINE).matcher(code).find()) {
                if (missing.length() > 0) {
                    missing.append(", ");
                }
                missing.append(name);
            }
        }
        check(missing.length() == 0, String.format("все проверки T0..T%d на месте (нет: %s)",
                CHECKS.length - 1, missing.length() == 0 ? "-" : missing));

        final String[] lines = code.split("\r?\n");
        final StringBuilder bare = new StringBuilder();
        int guarded = 0;
        for (int i = 0; i < lines.length; i++) {
            final Matcher m = CHECK_CALL.matcher(lines[i]);
            if (!m.find()) {
                continue;
            }
            boolean paused = false;
            for (int j = i + 1; j < lines.length; j++) {
                if (lines[j].trim().isEmpty()) {
                    continue;
                }
                paused = PAUSE_CALL.matcher(lines[j]).find();
                break;
            }
            if (paused) {
                guarded++;
            } else {
                if (bare.length() > 0) {
                    bare.append(", ");
                }
                bare.append(m.group(1)).append(":").append(i + 1);
            }
        }
        check((guarded > 0) && (bare.length() == 0),
              String.format("каждый вызов проверки прикрыт паузой (прикрыто %d, без паузы: %s)",
                            guarded, bare.length() == 0 ? "-" : bare));
    }

    /**
     * Подсказка и измеряемый кадр не должны попадать на один экран: печать поверх кадра
     * сдвигает его прокруткой, и оператор читает не тот замер - именно так выглядел
     * первый живой прогон. Правила текстовые, потому что ни очистку, ни прокрутку без
     * экрана не измерить: печатаемая подсказка обязана идти сразу за {@code newFrame},
     * а первый вывод после паузы-ожидания - только после очистки кадра.
     */
    private static void checkScreenDiscipline(final @NotNull String source) {
        final String[] code = stripLiterals(stripComments(source)).split("\r?\n");

        int hints = 0;
        final StringBuilder onFrame = new StringBuilder();
        for (int i = 0; i < code.length; i++) {
            final Matcher m = HINT_PRINT.matcher(code[i]);
            if (!m.find()) {
                continue;
            }
            hints++;
            boolean afterClean = false;
            for (int j = i - 1; j >= 0; j--) {
                if (code[j].trim().isEmpty()) {
                    continue;
                }
                afterClean = NEW_FRAME_CALL.matcher(code[j]).find();
                break;
            }
            if (!afterClean) {
                if (onFrame.length() > 0) {
                    onFrame.append(", ");
                }
                onFrame.append(m.group(1)).append(":").append(i + 1);
            }
        }
        check((hints > 0) && (onFrame.length() == 0),
              String.format("каждая из %d подсказок печатается на чистом экране (без newFrame: %s)",
                            hints, (onFrame.length() == 0 ? "-" : onFrame)));

        final StringBuilder dirtyFrame = new StringBuilder();
        for (final String name : CHECKS) {
            final int at = indexOfProcedure(code, name);
            if (at < 0) {
                continue;
            }
            int pause = -1;
            for (int i = at; i < code.length; i++) {
                if (PAUSE_CALL.matcher(code[i]).find()) {
                    pause = i;
                    break;
                }
            }
            if ((pause >= 0) && !frameClearedBeforeOutput(code, pause + 1)) {
                if (dirtyFrame.length() > 0) {
                    dirtyFrame.append(", ");
                }
                dirtyFrame.append(name);
            }
        }
        check(dirtyFrame.length() == 0,
              "после паузы кадр очищен до первого вывода (без очистки: "
                      + (dirtyFrame.length() == 0 ? "-" : dirtyFrame) + ")");
    }

    /** Строка с меткой процедуры проверки в первой колонке, или {@code -1}. */
    private static int indexOfProcedure(final @NotNull String[] code, final @NotNull String name) {
        final Pattern head = Pattern.compile("^" + name + "\\b");
        for (int i = 0; i < code.length; i++) {
            if (head.matcher(code[i]).find()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Встретилась ли очистка кадра раньше первого вывода на экран. Свой вывод {@code newFrame}
     * не считается: он и есть очистка.
     */
    private static boolean frameClearedBeforeOutput(final @NotNull String[] code, final int from) {
        for (int i = from; i < code.length; i++) {
            if (FRAME_CLEAN.matcher(code[i]).find()) {
                return true;
            }
            if (SCREEN_TOUCH.matcher(code[i]).find()) {
                return false;
            }
        }
        return false;
    }

    /**
     * Отметка ассемблера о повторной записи адреса означает, что две метки оказались
     * на одних байтах: данные затёрты, и часть замеров читает чужие байты.
     */
    private static void checkListing(final @NotNull List<String> listing) {
        int marks = 0;
        for (final String line : listing) {
            if (line.contains(OVERWRITE_MARK)) {
                marks++;
                System.out.println("  ОШИБКА: " + line.trim());
            }
        }
        check(!listing.isEmpty() && (marks == 0),
              String.format("листинг собран (%d строк) и без отметок «%s» (мест %d)",
                            listing.size(), OVERWRITE_MARK, marks));
    }

    /**
     * Сохраняет собранный образ рядом с прочими пробниками - приёмка делается прогоном
     * в эмуляторе, и бинарь должен быть под рукой без ручного копирования.
     */
    private static void save(final byte @NotNull [] image) {
        try {
            Files.createDirectories(DELIVERABLE.getParent());
            Files.write(DELIVERABLE, image);
            System.out.println("VT52TST.COM сохранён: " + DELIVERABLE.toAbsolutePath()
                                       + " (" + image.length + " байт)");
        } catch (final IOException e) {
            fFailed++;
            System.out.println("  ОШИБКА: не удалось сохранить VT52TST.COM: " + e);
        }
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    // Разбор исходника
    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=

    /**
     * Убирает комментарии: точка с запятой вне апострофных и кавычекных литералов.
     * Текст комментариев помянут в заголовке и в пояснениях к проверкам и иначе дал бы
     * ложные попадания по адресам RAMFOS.
     */
    private static @NotNull String stripComments(final @NotNull String source) {
        final StringBuilder out = new StringBuilder(source.length());
        for (final String line : source.split("\r?\n")) {
            out.append(lineHead(line)).append('\n');
        }
        return out.toString();
    }

    /** Тот же заголовок строки, без хвостового комментария. */
    private static @NotNull String lineHead(final @NotNull String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            final char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    // Двойной ограничитель внутри литерала - сам литерал, а не конец.
                    if (((i + 1) < line.length()) && (line.charAt(i + 1) == quote)) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if ((c == '\'') || (c == '"')) {
                quote = c;
            } else if (c == ';') {
                return line.substring(0, i);
            }
        }
        return line;
    }

    /**
     * Заменяет содержимое строковых литералов пробелами: в надписях встречаются
     * слова вида {@code T8}, {@code ESC F}, и они не обращения к RAMFOS.
     */
    private static @NotNull String stripLiterals(final @NotNull String source) {
        final StringBuilder out = new StringBuilder(source);
        char quote = 0;
        for (int i = 0; i < out.length(); i++) {
            final char c = out.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    if (((i + 1) < out.length()) && (out.charAt(i + 1) == quote)) {
                        out.setCharAt(i, ' ');
                        out.setCharAt(i + 1, ' ');
                        i++;
                    } else {
                        quote = 0;
                    }
                } else if ((c != '\n') && (c != '\r')) {
                    out.setCharAt(i, ' ');
                }
            } else if ((c == '\'') || (c == '"')) {
                quote = c;
            }
        }
        return out.toString();
    }

    /** Номер строки исходника по смещению в тексте - для сообщения об ошибке. */
    private static int lineOf(final @NotNull String source, final int offset) {
        int line = 1;
        for (int i = 0; (i < offset) && (i < source.length()); i++) {
            if (source.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static int countOccurrences(final @NotNull String text, final @NotNull Pattern pattern) {
        final Matcher m = pattern.matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    // Разбор образа
    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=

    /** Число вхождений байтовой последовательности в образ. */
    private static int countSequence(final byte @NotNull [] image, final byte @NotNull [] seq) {
        int hits = 0;
        for (int i = 0; (i + seq.length) <= image.length; i++) {
            boolean same = true;
            for (int k = 0; k < seq.length; k++) {
                if (image[i + k] != seq[k]) {
                    same = false;
                    break;
                }
            }
            if (same) {
                hits++;
            }
        }
        return hits;
    }

    private static boolean inImage(final @Nullable Integer addr, final int length) {
        return (addr != null) && (addr >= ORG) && ((addr - ORG) < length);
    }

    private static int u8(final byte @NotNull [] image, final int addr) {
        return image[addr - ORG] & 0xFF;
    }

    private static boolean equalsAt(final byte @NotNull [] image, final int addr, final int @NotNull [] expect) {
        if ((addr < ORG) || ((addr - ORG + expect.length) > image.length)) {
            return false;
        }
        for (int i = 0; i < expect.length; i++) {
            if (u8(image, addr + i) != expect[i]) {
                return false;
            }
        }
        return true;
    }

    private static @NotNull String dump(final byte @NotNull [] image, final int addr, final int count) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(i == 0 ? "" : ", ").append(String.format("%02Xh", u8(image, addr + i)));
        }
        return sb.toString();
    }

    /** Значение байта по адресу метки, null - если метки нет или она вне образа. */
    private static @Nullable Integer cellAt(final @Nullable Integer addr, final byte @NotNull [] image) {
        return inImage(addr, image.length) ? Integer.valueOf(u8(image, addr)) : null;
    }

    private static @NotNull String calibrationDump(final int at, final byte @NotNull [] image) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CALIBRATION.length; i++) {
            sb.append(i == 0 ? "" : " ")
              .append(u8(image, at + 2 * i)).append('/').append(u8(image, at + 2 * i + 1));
        }
        return sb.toString();
    }

    private static @NotNull String extent(final @Nullable Integer begin, final @Nullable Integer end) {
        if ((begin == null) || (end == null)) {
            return "метки отсутствуют";
        }
        return String.format("%04Xh..%04Xh", begin, end);
    }

    private static @NotNull String hex(final @Nullable Integer value) {
        return value == null ? "нет" : String.format("%04Xh", value);
    }

    /** Ожидаемые байты таблицы в сообщении - в той же записи, что и байты образа. */
    private static @NotNull String hex(final int @NotNull [] bytes) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bytes.length; i++) {
            sb.append(i == 0 ? "" : ", ").append(String.format("%02Xh", bytes[i]));
        }
        return sb.append(", 00h").toString();
    }

    private static void checkEquals(final @NotNull Map<String,Integer> sym, final @NotNull String name,
                                    final int expected, final @NotNull String comment) {
        final Integer got = sym.get(name);
        check((got != null) && (got == expected),
              String.format("%s: %s=%s, ожидалось %s", comment, name, hex(got), String.format("%04Xh", expected)));
    }

    private static void check(final boolean ok, final @NotNull String comment) {
        if (ok) {
            fPassed++;
        } else {
            fFailed++;
        }
        System.out.println((ok ? "  OK   " : "  ОШИБКА: ") + comment);
    }

    /**
     * Помечает проверку пропущенной: она не проходит и не падает, а просто невозможна
     * (например, без собранного образа).
     */
    private static void skip(final @NotNull String comment) {
        System.out.println("  ПРОПУСК " + comment);
    }

    /**
     * Печатает список ошибок трансляции - отдельным методом, чтобы вызовы оставались
     * короткими.
     */
    private static void dumpErrors(final @NotNull List<String> errors) {
        for (final String error : errors) {
            System.out.println("  ОШИБКА: " + error);
        }
    }

    /**
     * Итог прогона и код возврата: самопроверка запускается как шаг сборки.
     */
    private static void finish() {
        System.out.printf("passed=%d failed=%d%n", fPassed, fFailed);
        System.exit(fFailed == 0 ? 0 : 1);
    }
}
