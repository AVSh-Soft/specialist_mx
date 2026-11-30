package ru.avsh.specialist.mx.cpm;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Проверка конвертера CP/M на настоящих образах дисков.
 *
 * <p>Каждый эталонный образ из {@code src/test/resources/cpm} прогоняется по одному сценарию:
 * файл читается через {@link CpmImageReader}, пересобирается через {@link CpmImageWriter}
 * в образ «Специалиста MX» (800 КБ, 4 системные дорожки), затем снова читается и сверяется
 * побайтно с исходными данными. Дополнительно у каждого образа проверяется, что
 * {@link DiskProfileFactory} определяет именно тот профиль, для которого образ предназначен.
 *
 * <p>Совет из первоисточника (передан пользователем): синтетические образы проверяют только
 * арифметику раскладки, а реальные ловят то, что синтетика скрывает — обрыв кода после байта
 * 0x1A в текстовых файлах, освобождённые записи (0xE5) в середине каталога, мусор в полях
 * атрибутов, нестандартные имена с битом атрибута в старшем бите. Поэтому здесь работают
 * только образы, снятые с настоящих дисков.
 *
 * @author -=AVSh=-
 */
public final class CpmConverterSelfTest {

    /** Каталог эталонных образов. */
    private static final String RESOURCE_DIR = "src/test/resources/cpm";

    /**
     * Эталонный образ и профиль, который для него должен определить {@link DiskProfileFactory}.
     */
    private static final class Sample {
        final String      fFileName;
        final String      fProfileName;
        final int         fFileCount;
        final String      fLargestFile;
        final int         fLargestSize;
        final boolean     fNeedsLoaderShift;

        Sample(final String fileName,
               final String profileName,
               final int    fileCount,
               final String largestFile,
               final int    largestSize) {
            this(fileName, profileName, fileCount, largestFile, largestSize, false);
        }

        /**
         * @param needsLoaderShift true — образ с загрузчиком в начале файла: его файлы читаются
         *                         только через {@link DiskProfileFactory#readAllFiles}, потому что
         *                         перед разбором с начала файла снимаются 32 байта загрузчика
         */
        Sample(final String  fileName,
               final String  profileName,
               final int     fileCount,
               final String  largestFile,
               final int     largestSize,
               final boolean needsLoaderShift) {
            this.fFileName           = fileName;
            this.fProfileName        = profileName;
            this.fFileCount          = fileCount;
            this.fLargestFile        = largestFile;
            this.fLargestSize        = largestSize;
            this.fNeedsLoaderShift   = needsLoaderShift;
        }
    }

    /**
     * Эталонные образы. Число файлов и размеры сняты с самих образов и служат контрольной
     * суммой: если читатель каталога сдвинется, изменится и они.
     *
     * <p>По одному образу на семейство. Osborne 1 SSSD (100 КБ) в набор не входит:
     * {@code os1syss.td0} — не образ Osborne, и собранный из него «{@code .img}» читался только
     * потому, что профиль подгонялся под него. Держать такой эталон в наборе нельзя: он
     * закрепляет ошибку раскладки вместо того, чтобы её ловить.
     *
     * <p>{@code Ep.kdi} — образ с сайта Корвета (каталог 8020): раскладка объявлена в первом
     * секторе (блок параметров диска CP/M), каталог через две дорожки, у файла {@code EP.COM}
     * 16 последовательных экстентов. Он проверяет чтение длинного файла, чего остальные
     * эталоны не дают.
     *
     * <p>{@code bstam.img} — настоящий образ дискеты IBM 8" SSSD с дистрибутивом BSTAM
     * от Byrom Software (256 256 байт, 77 дорожек по 26 секторов по 128 байт, две системные
     * дорожки). Это единственный эталон с перемежением на 6 и с системной областью, размер
     * которой не кратен блоку (6656 против 1024): без него таблица перемежения проверялась
     * только синтетикой. В {@code RECEIVE.COM} и {@code TRANSMIT.COM} одинаковое начало
     * ({@code c3 5e 09} — переход на общий код BIOS BSTAM), а {@code UDEC.HEX} начинается
     * с {@code :10010300} — тот адрес, что объявлен {@code BEGIN ORG 103H} в {@code UDEC.ASM}.
     */
    private static final Sample[] SAMPLES = {
            new Sample("os1sysd.img", "Osborne 1 SSDD (200 KB)", 16, "HELP.COM", 20480),
            new Sample("bstam.img", "IBM 8\" SSSD (250 KB)", 38, "TRANSMIT.COM", 8960),
            new Sample("CPM_TurboPascalZ80.odi", "Specialist MX (800 KB)", 31, "GRAPH.PK2", 112640),
            // https://zxbyte.org/download.htm
            new Sample("cpm_sys.kdi", "Specialist MX (loader) — cpm_sys.kdi", 21, "WSOVLY1.OVR", 34048, true),
            new Sample("Ep.kdi", "«CP/M-образ с раскладкой в первом секторе» 160x1x5x1024 (800 KB, block 2048, 128 dir, 2 sys) — Ep.kdi",
                    36, "EP.COM", 45312),
    };

    private CpmConverterSelfTest() {
        //
    }

    /**
     * Точка входа.
     *
     * @param args аргументы командной строки (не используются)
     * @throws Exception если проверка не прошла
     */
    public static void main(final String[] args) throws Exception {
        final Path tempDir = Files.createTempDirectory("spmx_cpm_selftest_");
        int passed = 0;
        try {
            for (final Sample sample : SAMPLES) {
                checkSample(tempDir, sample);
                passed++;
            }
        } finally {
            deleteRecursively(tempDir);
        }
        System.out.println(String.format(
                "CpmConverterSelfTest: OK (passed=%d failed=0)", passed));
    }

    /**
     * Прогоняет один эталонный образ: определение профиля, чтение, пересборку и сверку.
     *
     * @param tempDir временный каталог
     * @param sample  эталон
     * @throws IOException  если файл не читается или не пишется
     * @throws AssertionError если результат не совпал с эталоном
     */
    private static void checkSample(final Path tempDir, final Sample sample) throws IOException {
        final File source = new File(RESOURCE_DIR, sample.fFileName);
        if (!source.isFile()) {
            throw new AssertionError("Нет эталонного образа: " + source.getPath());
        }

        final DiskProfile detected = DiskProfileFactory.detect(source);
        if (!sample.fProfileName.equals(detected.getName())) {
            throw new AssertionError(String.format(
                    "[%s] неверный профиль: ожидался '%s', получен '%s'",
                    sample.fFileName, sample.fProfileName, detected.getName()));
        }

        final List<CpmImageReader.CpmFile> original = sample.fNeedsLoaderShift
                ? DiskProfileFactory.readAllFiles(source)
                : new CpmImageReader(source, detected).readAllFiles();
        if (original.size() != sample.fFileCount) {
            throw new AssertionError(String.format(
                    "[%s] неверное число файлов: ожидалось %d, прочитано %d",
                    sample.fFileName, sample.fFileCount, original.size()));
        }
        checkLargest(original, sample);

        final File rebuiltFile = tempDir.resolve(sample.fFileName.replace('.', '_') + "_rebuilt.odi")
                .toFile();
        final CpmImageWriter writer = new CpmImageWriter(DiskProfile.SPECIALIST_MX, true);
        writer.writeFiles(original, false);
        writer.saveTo(rebuiltFile);

        if (!DiskProfile.SPECIALIST_MX.getName()
                .equals(DiskProfileFactory.detect(rebuiltFile).getName())) {
            throw new AssertionError("[" + sample.fFileName + "] пересобранный образ не опознан");
        }

        final List<CpmImageReader.CpmFile> rebuilt = new CpmImageReader(
                rebuiltFile, DiskProfile.SPECIALIST_MX).readAllFiles();
        if (original.size() != rebuilt.size()) {
            throw new AssertionError(String.format(
                    "[%s] после пересборки %d файлов вместо %d",
                    sample.fFileName, rebuilt.size(), original.size()));
        }

        for (int i = 0; i < original.size(); i++) {
            final CpmImageReader.CpmFile expected = original.get(i);
            final CpmImageReader.CpmFile actual   = rebuilt.get(i);
            if (!expected.getName().equals(actual.getName())) {
                throw new AssertionError(String.format(
                        "[%s] файл %d после пересборки называется %s вместо %s",
                        sample.fFileName, i, actual.getName(), expected.getName()));
            }
            if (!Arrays.equals(expected.getData(), actual.getData())) {
                throw new AssertionError(String.format(
                        "[%s] содержимое %s изменилось при пересборке",
                        sample.fFileName, expected.getName()));
            }
            if ((expected.isSystem() != actual.isSystem())
                    || (expected.isReadOnly() != actual.isReadOnly())) {
                throw new AssertionError(String.format(
                        "[%s] у %s потеряны атрибуты при пересборке (системный %b→%b, только чтение %b→%b)",
                        sample.fFileName, expected.getName(),
                        expected.isSystem(), actual.isSystem(),
                        expected.isReadOnly(), actual.isReadOnly()));
            }
        }
        System.out.println(String.format("  [PASS] %-22s %-42s %2d файлов",
                sample.fFileName, sample.fProfileName, original.size()));
    }

    /**
     * Проверяет, что самый большой файл образа прочитан своей настоящей длины.
     *
     * Длина берётся не из поля {@code rc} записи каталога (оно неоднозначно), а из числа
     * назначенных блоков: у больших файлов ошибка в экстент-арифметике сокращает или
     * удлиняет файл — эта проверка её и ловит.
     *
     * @param files  прочитанные файлы
     * @param sample эталон
     */
    private static void checkLargest(final List<CpmImageReader.CpmFile> files, final Sample sample) {
        CpmImageReader.CpmFile largest = null;
        for (final CpmImageReader.CpmFile file : files) {
            if ((largest == null) || (file.getData().length > largest.getData().length)) {
                largest = file;
            }
        }
        if ((largest == null) || !sample.fLargestFile.equals(largest.getName())
                || (largest.getData().length != sample.fLargestSize)) {
            throw new AssertionError(String.format(
                    "[%s] самый большой файл: ожидался %s (%d байт), получен %s (%d байт)",
                    sample.fFileName, sample.fLargestFile, sample.fLargestSize,
                    (largest == null) ? "нет" : largest.getName(),
                    (largest == null) ? 0 : largest.getData().length));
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
