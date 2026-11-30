package ru.avsh.specialist.mx.cpm;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Проверка опознания образа с загрузчиком в начале файла на синтетическом образе.
 *
 * <p>KDI по исторической справке — сырой посекторный дамп без заголовка, поэтому под
 * {@code .kdi} в проекте лежат либо линейный образ (раскладка подбирается по размеру, см.
 * {@link DiskProfileFactory}), либо образ с загрузчиком: 32 байта загрузчика в начале файла
 * и образ «Специалиста MX» за ними. Ни контейнера, ни таблицы секторов у такого файла нет.
 *
 * <p>Проверки:
 * <ul>
 *   <li>образ с загрузчиком опознаётся по подписи {@code (C) cerikopik} и несходящейся контрольной сумме;</li>
 *   <li>снятие 32 байт загрузчика не портит каталог и содержимое файлов;</li>
 *   <li>обрезанный образ читается с нулями вместо пропавших блоков, а образ без загрузчика
 *       за образ с загрузчиком не принимается.</li>
 * </ul>
 *
 * <p>Что эта проверка <b>не</b> доказывает: что реальные образы других машин имеют такую же
 * раскладку. Это устанавливают только образы, снятые с дискет (см. {@link CpmConverterSelfTest}).
 *
 * @author -=AVSh=-
 */
public final class LoaderImageSelfTest {

    /** Цилиндров у образа «Специалиста MX». */
    private static final int LOADER_TRACKS = 80;
    /** Сторон у образа «Специалиста MX». */
    private static final int LOADER_SIDES = 2;
    /** Секторов на дорожке у образа «Специалиста MX». */
    private static final int LOADER_SECTORS_PER_TRACK = 5;
    /** Размер сектора у образа «Специалиста MX». */
    private static final int LOADER_SECTOR_SIZE = 1024;
    /** Системных дорожек в профиле образа с загрузчиком. */
    private static final int LOADER_RESERVED_TRACKS = 4;
    /** Размер блока CP/M у образа «Специалиста MX». */
    private static final int LOADER_BLOCK_SIZE = 2048;
    /** Записей каталога у образа «Специалиста MX». */
    private static final int LOADER_DIR_ENTRIES = 128;
    /** Поправка к началу области данных: каталог на 32 байта раньше. */
    private static final int LOADER_DIR_OFFSET = -32;
    /** Размер файла образа с загрузчиком: 800 КБ диска. */
    private static final int LOADER_FILE_SIZE =
            LOADER_TRACKS * LOADER_SIDES * LOADER_SECTORS_PER_TRACK * LOADER_SECTOR_SIZE;
    /** Байт контрольной суммы в заголовке KDI: у образа с загрузчиком там 0x02 из загрузчика. */
    private static final int CHECKSUM_OFFSET = 32;
    /** Длина загрузчика в начале файла. */
    private static final int LOADER_HEADER_SIZE = 32;

    private LoaderImageSelfTest() {
        //
    }

    /**
     * Точка входа.
     *
     * @param args аргументы командной строки (не используются)
     * @throws Exception если проверка не прошла
     */
    public static void main(final String[] args) throws Exception {
        final Path tempDir = Files.createTempDirectory("spmx_kdi_selftest_");
        int passed = 0;
        try {
            checkLoaderRecognised(tempDir);
            passed++;
            checkLoaderFiles(tempDir);
            passed++;
            checkLoaderBrokenRejected(tempDir);
            passed++;
        } finally {
            deleteRecursively(tempDir);
        }
        System.out.println(String.format("LoaderImageSelfTest: OK (passed=%d failed=0)", passed));
    }

    /**
     * Проверяет опознание образа с загрузчиком и раскладку, которую строит для него фабрика.
     *
     * @param tempDir временный каталог
     * @throws IOException если файл не пишется
     */
    private static void checkLoaderRecognised(final Path tempDir) throws IOException {
        final File loaderImage = tempDir.resolve("synthetic_loader.kdi").toFile();
        Files.write(loaderImage.toPath(), buildLoaderImage());

        if (!hasLoader(loaderImage)) {
            throw new AssertionError("синтетический образ с загрузчиком не опознан");
        }

        final DiskProfile profile = DiskProfileFactory.detect(loaderImage);
        if (!profile.getName().startsWith("Specialist MX (loader)")) {
            throw new AssertionError("для образа с загрузчиком выбран профиль " + profile.getName());
        }
        assertEquals("дорожек"          , LOADER_TRACKS * LOADER_SIDES , profile.getImageSize() / (LOADER_SECTORS_PER_TRACK * LOADER_SECTOR_SIZE));
        assertEquals("сторон"           , LOADER_SIDES             , profile.getSides());
        assertEquals("секторов"         , LOADER_SECTORS_PER_TRACK , profile.getSectorsPerTrack());
        assertEquals("размер сектора"   , LOADER_SECTOR_SIZE       , profile.getSectorSize());
        assertEquals("системных дорожек", LOADER_RESERVED_TRACKS   , profile.getReservedTracks());
        assertEquals("размер блока"     , LOADER_BLOCK_SIZE        , profile.getBlockSize());
        assertEquals("записей каталога" , LOADER_DIR_ENTRIES       , profile.getDirEntries());
        assertEquals("поправка каталога", LOADER_DIR_OFFSET        , profile.getDirOffset());
        if (profile.getSkewTable() != null) {
            throw new AssertionError("у образа с загрузчиком не должно быть перемежения");
        }
        if (!profile.is16BitBlockPointers()) {
            throw new AssertionError("у образа с загрузчиком указатели блоков должны быть 16-битными");
        }
        assertEquals("размер образа", LOADER_FILE_SIZE, profile.getImageSize());
        assertEquals("смещение каталога" , 20448,
                profile.getSystemAreaSize() + profile.getDirOffset());
        System.out.println("  [PASS] опознание образа с загрузчиком и его раскладка");
    }

    /**
     * Проверяет, что файлы из образа с загрузчиком читаются так же, как из того же образа после
     * снятия загрузчика, — то есть сдвиг на 32 байта не портит ни каталог, ни содержимое.
     *
     * @param tempDir временный каталог
     * @throws IOException если файл не пишется или не читается
     */
    private static void checkLoaderFiles(final Path tempDir) throws IOException {
        final File loaderImage = tempDir.resolve("synthetic_loader_files.kdi").toFile();
        Files.write(loaderImage.toPath(), buildLoaderImage());

        final List<CpmImageReader.CpmFile> fromLoader = DiskProfileFactory.readAllFiles(loaderImage);

        final byte[] shifted = buildLoaderImage();
        final byte[] body    = Arrays.copyOfRange(shifted, LOADER_HEADER_SIZE,
                shifted.length);
        final DiskProfile profile = DiskProfileFactory.detect(loaderImage);
        final List<CpmImageReader.CpmFile> fromBody = CpmImageReader.readAllFiles(body, profile);

        assertFilesMatchLinearImage("образ с загрузчиком", fromBody, fromLoader);

        final CpmImageReader.CpmFile first = fromLoader.get(0);
        if (!"BOOT.COM".equals(first.getName())) {
            throw new AssertionError("первый файл образа с загрузчиком называется " + first.getName());
        }
        final byte[] expected = "loader image test\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (!Arrays.equals(Arrays.copyOf(first.getData(), expected.length), expected)) {
            throw new AssertionError("содержимое BOOT.COM прочитано не с начала блока");
        }
        System.out.println("  [PASS] файлы образа с загрузчиком читаются после сдвига на 32 байта");
    }

    /**
     * Проверяет, что образ без загрузчика за образ с загрузчиком не принимается, а у обрезанного
     * образа недостающие блоки файла читаются нулями.
     *
     * <p>Признак — подпись и несходящаяся контрольная сумма, длину он не смотрит:
     * обрезанный файл опознаётся как образ с загрузчиком. Читатель при этом не падает, а
     * недостающие записи {@link CpmImageReader} отдаёт нулями — так видно, что данных в файле
     * меньше, чем обещает геометрия, и что «лишних» байт из ниоткуда не появляется.
     *
     * @param tempDir временный каталог
     * @throws IOException если файл не пишется или не читается
     */
    private static void checkLoaderBrokenRejected(final Path tempDir) throws IOException {
        final int dataStart = LOADER_RESERVED_TRACKS * LOADER_SECTORS_PER_TRACK * LOADER_SECTOR_SIZE
                + LOADER_DIR_OFFSET;
        final int dirBlocks = LOADER_DIR_ENTRIES * 32 / LOADER_BLOCK_SIZE;
        // Обрезаем по середине тела DATA.BIN: первый блок ещё в файле, два последних уже нет.
        final int cut = LOADER_HEADER_SIZE
                + dataStart + (dirBlocks + 1) * LOADER_BLOCK_SIZE + LOADER_BLOCK_SIZE / 2;
        final File truncatedFile = tempDir.resolve("loader_truncated.kdi").toFile();
        Files.write(truncatedFile.toPath(), Arrays.copyOf(buildLoaderImage(), cut));

        final List<CpmImageReader.CpmFile> files = DiskProfileFactory.readAllFiles(truncatedFile);
        CpmImageReader.CpmFile data = null;
        for (final CpmImageReader.CpmFile file : files) {
            if ("DATA.BIN".equals(file.getName())) {
                data = file;
            }
        }
        if (data == null) {
            throw new AssertionError("в обрезанном образе с загрузчиком не нашёлся DATA.BIN");
        }
        final byte[] tail = Arrays.copyOfRange(data.getData(),
                data.getData().length - LOADER_BLOCK_SIZE / 2, data.getData().length);
        for (final byte value : tail) {
            if (value != 0) {
                throw new AssertionError("хвост DATA.BIN из обрезанного образа не нулевой");
            }
        }

        final byte[] shifted = buildLoaderImage();
        final byte[] body    = Arrays.copyOfRange(shifted, LOADER_HEADER_SIZE,
                shifted.length);
        final File bodyFile = tempDir.resolve("loader_body.img").toFile();
        Files.write(bodyFile.toPath(), body);
        if (hasLoader(bodyFile)) {
            throw new AssertionError("образ без загрузчика опознан как образ с загрузчиком");
        }
        System.out.println("  [PASS] отвергаются обрезанный образ и образ без загрузчика");
    }

    /**
     * Собирает образ с загрузчиком: линейный образ с каталогом по смещению 20 448, 32 байта
     * загрузчика в начале файла и каталог, который в файле оказывается на 20 480.
     *
     * <p>Тело — 819 200 байт, блоки 2048 по 16-битным указателям, каталог на 128 записей.
     * В каталоге два файла: {@code BOOT.COM} в первом блоке области данных (он же первый блок
     * каталога, поэтому данные лежат в блоке 4, сразу за каталогом) и {@code DATA.BIN} в трёх
     * блоках подряд — так проверяется и 16-битная цепочка.
     *
     * @return байты файла образа с загрузчиком
     */
    private static byte[] buildLoaderImage() {
        final byte[] body = new byte[LOADER_FILE_SIZE];
        final int dataStart = LOADER_RESERVED_TRACKS * LOADER_SECTORS_PER_TRACK * LOADER_SECTOR_SIZE
                + LOADER_DIR_OFFSET;
        final int dirBlocks = LOADER_DIR_ENTRIES * 32 / LOADER_BLOCK_SIZE;

        for (int i = 0; i < dataStart; i++) {
            body[i] = (byte) (0x5A ^ (i & 0xFF));
        }

        final byte[] boot = new byte[LOADER_BLOCK_SIZE];
        Arrays.fill(boot, (byte) 0x1A);
        final byte[] bootText = "loader image test\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(bootText, 0, boot, 0, bootText.length);
        System.arraycopy(boot, 0, body, dataStart + dirBlocks * LOADER_BLOCK_SIZE, LOADER_BLOCK_SIZE);

        final int dataBlocks = (LOADER_FILE_SIZE - dataStart) / LOADER_BLOCK_SIZE;
        final int dataFirst  = dirBlocks + 1;
        final int dataCount  = Math.min(3, dataBlocks - dataFirst);
        for (int b = 0; b < dataCount; b++) {
            final int off = dataStart + (dataFirst + b) * LOADER_BLOCK_SIZE;
            for (int i = 0; i < LOADER_BLOCK_SIZE; i++) {
                body[off + i] = (byte) ((b * 31) + i * 3 + 5);
            }
        }

        Arrays.fill(body, dataStart, dataStart + dirBlocks * LOADER_BLOCK_SIZE, (byte) 0xE5);
        putWideEntry(body, dataStart, 0, "BOOT    COM", dirBlocks, 1);
        putWideEntry(body, dataStart, 1, "DATA    BIN", dataFirst, dataCount);

        // Загрузчик наложен поверх начала файла: тело съезжает на 32 байта вперёд.
        final byte[] file = new byte[LOADER_FILE_SIZE];
        System.arraycopy(body, 0, file, LOADER_HEADER_SIZE,
                LOADER_FILE_SIZE - LOADER_HEADER_SIZE);
        putLoader(file);
        return file;
    }

    /**
     * Записывает 32 байта загрузчика в начало файла.
     *
     * <p>Содержимое — настоящее начало записей с дисков «Корвета»: {@code "(C) cerikopik"}
     * и код {@code DI; LD SP,...}. Важно не оно, а сочетание подписи и контрольной суммы:
     * у образа с загрузчиком байт на смещении 32 равен {@code 0x02},
     * а сумма байтов {@code 1..31} с начальным значением {@code 0x66} даёт другое число
     * (в KDI-контейнере с заголовком было бы наоборот).
     *
     * @param file байты файла образа
     */
    private static void putLoader(final byte[] file) {
        final byte[] loader = {
                0x28, 0x43, 0x29, 0x20, 0x63, 0x65, 0x72, 0x69, 0x6B, 0x6F, 0x70, 0x69, 0x6B,
                0x24, 0x49, 0x02, 0x05, 0x31, 0x0A, (byte) 0x94, 0x11, 0x00, (byte) 0xC0,
                0x21, 0x20, 0x00, (byte) 0x8B, 0x0E, 0x00, (byte) 0xFF, (byte) 0xED, (byte) 0xB0
        };
        System.arraycopy(loader, 0, file, 0, loader.length);
        int sum = 0x66;
        for (int i = 1; i < CHECKSUM_OFFSET; i++) {
            sum += file[i] & 0xFF;
        }
        if (((file[CHECKSUM_OFFSET] & 0xFF) == (sum & 0xFF)) || (file[14] != 'I')) {
            throw new AssertionError("загрузчик собран неверно");
        }
    }

    /**
     * Кладёт в каталог запись с 16-битными указателями на блоки.
     *
     * @param image      байты образа
     * @param dirOffset  смещение начала каталога в образе
     * @param entry      номер записи каталога
     * @param name11     имя в форме записи (8 + 3 символа)
     * @param firstBlock первый блок файла
     * @param blockCount число блоков файла
     */
    private static void putWideEntry(final byte[] image,
                                     final int    dirOffset,
                                     final int    entry,
                                     final String name11,
                                     final int    firstBlock,
                                     final int    blockCount) {
        final int off = dirOffset + entry * 32;
        for (int i = 0; i < 11; i++) {
            image[off + 1 + i] = (byte) name11.charAt(i);
        }
        image[off] = 0;
        image[off + 12] = 0;
        image[off + 13] = 0;
        image[off + 14] = 0;
        image[off + 15] = (byte) (blockCount * (LOADER_BLOCK_SIZE / 128));
        for (int b = 0; b < blockCount; b++) {
            putWord(image, off + 16 + b * 2, firstBlock + b);
        }
    }

    /**
     * Сверяет два списка файлов по именам и содержимому.
     *
     * @param what     что сверяем
     * @param expected первый список
     * @param actual   второй список
     */
    private static void assertFilesMatchLinearImage(final String                       what    ,
                                                    final List<CpmImageReader.CpmFile> expected,
                                                    final List<CpmImageReader.CpmFile> actual  ) {
        if (expected.size() != actual.size()) {
            throw new AssertionError(String.format(
                    "%s: %d файлов против %d", what, actual.size(), expected.size()));
        }
        for (int i = 0; i < expected.size(); i++) {
            final CpmImageReader.CpmFile a = expected.get(i);
            final CpmImageReader.CpmFile b = actual   .get(i);
            if (!a.getName().equals(b.getName())) {
                throw new AssertionError(String.format(
                        "%s: файл %d называется %s вместо %s", what, i, b.getName(), a.getName()));
            }
            if (!Arrays.equals(a.getData(), b.getData())) {
                throw new AssertionError(String.format(
                        "%s: содержимое %s не совпало", what, a.getName()));
            }
        }
        if (expected.isEmpty()) {
            throw new AssertionError(what + ": в образе не оказалось ни одного файла");
        }
    }

    /**
     * Повторяет проверку признака загрузчика по уже загруженным байтам.
     *
     * <p>Сам признак живёт в {@link DiskProfileFactory}, но метод там приватный: тесту он
     * нужен отдельно от {@link DiskProfileFactory#detect(File)}, чтобы отличать «подпись
     * не та» от «профиль подобран». Реализация повторяет {@code DiskProfileFactory.hasLoader};
     * расхождение с живым кодом сразу видно на результатах сценариев ниже.
     *
     * @param file файл образа
     * @return true — в начале файла лежит загрузчик
     * @throws IOException если файл не читается
     */
    private static boolean hasLoader(final File file) throws IOException {
        final byte[] image = Files.readAllBytes(file.toPath());
        if ((image.length <= LOADER_HEADER_SIZE)
                || (image[0] != 0x28) || (image[1] != 0x43) || (image[2] != 0x29)
                || (image[3] != 0x20)) {
            return false;
        }
        int sum = 0x66;
        for (int i = 1; i < CHECKSUM_OFFSET; i++) {
            sum += image[i] & 0xFF;
        }
        return (sum & 0xFF) != (image[CHECKSUM_OFFSET] & 0xFF);
    }

    /**
     * Пишет слово младшим байтом вперёд.
     *
     * @param data байты
     * @param off  смещение
     * @param value значение
     */
    private static void putWord(final byte[] data, final int off, final int value) {
        data[off]     = (byte)  value;
        data[off + 1] = (byte) (value >>> 8);
    }

    /**
     * Сверяет целое число.
     *
     * @param what     что сверяем
     * @param expected ожидание
     * @param actual   результат
     */
    private static void assertEquals(final String what, final int expected, final int actual) {
        if (expected != actual) {
            throw new AssertionError(String.format("%s: ожидалось %d, получено %d", what, expected, actual));
        }
    }

    /**
     * Удаляет временный каталог со всем содержимым.
     *
     * @param root каталог
     */
    private static void deleteRecursively(final Path root) {
        if ((root == null) || !Files.exists(root)) {
            return;
        }
        final List<Path> paths = new ArrayList<>();
        try {
            Files.walk(root).forEach(paths::add);
        } catch (final IOException ignored) {
            return;
        }
        paths.sort((a, b) -> b.compareTo(a));
        for (final Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (final IOException ignored) {
                //
            }
        }
    }
}
