package ru.avsh.specialist.mx.utils;

import org.junit.jupiter.api.Test;
import ru.avsh.specialist.mx.utils.FloppyDiskImage.Sector;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Самопроверка модели образа FDI ({@link FloppyDiskImage}) без GUI и процессора:
 * создание пустого образа, разбор потока "Запись дорожки", переформатирование геометрии,
 * сериализация и загрузка круглым обходом, признаки секторов.
 *
 * @author GigaCode
 */
public final class FdcImageSelfTest {
    private static int passed = 0;
    private static int failed = 0;

    /**
     * Конструктор не используется: класс запускается методом main.
     */
    private FdcImageSelfTest() {
        //
    }

    /**
     * Накопитель байтов потока форматирования с отступами стандартной разметки дорожки MFM.
     */
    private static final class TrackStream {
        private final ByteArrayOutputStream fOut = new ByteArrayOutputStream();

        void raw(final int value) {
            fOut.write(value);
        }

        void fill(final int value, final int count) {
            for (int i = 0; i < count; i++) {
                fOut.write(value);
            }
        }

        void sync() {
            fill(0x00, 12);
        }

        /**
         * Пишет заголовок сектора: три синхробайта (0xF5 -> 0xA1), метку 0xFE, поля C/H/R/N и CRC.
         *
         * @param crcOverride два готовых байта CRC вместо спецкода 0xF7, либо null
         */
        void header(final int c, final int h, final int r, final int n, final int[] crcOverride) {
            raw(0xF5); raw(0xF5); raw(0xF5); raw(0xFE);
            raw(c); raw(h); raw(r); raw(n);
            if (crcOverride != null) {
                raw(crcOverride[0]); raw(crcOverride[1]);
            } else {
                raw(0xF7);
            }
        }

        /**
         * Пишет область данных сектора: синхробайты, метку 0xFB/0xF8, тело и CRC.
         *
         * @param mark        метка данных (0xFB - обычные, 0xF8 - удалённые)
         * @param data        данные сектора
         * @param crcOverride два готовых байта CRC вместо спецкода 0xF7, либо null
         */
        void data(final int mark, final byte[] data, final int[] crcOverride) {
            raw(0xF5); raw(0xF5); raw(0xF5); raw(mark);
            fOut.write(data, 0, data.length);
            if (crcOverride != null) {
                raw(crcOverride[0]); raw(crcOverride[1]);
            } else {
                raw(0xF7);
            }
        }

        byte[] toByteArray() {
            return fOut.toByteArray();
        }
    }

    /**
     * Детерминированные данные сектора, зависящие от номера сектора.
     */
    private static byte[] testData(final int r, final int size) {
        final byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((r * 131 + i * 7) & 0xFF);
        }
        return data;
    }

    /**
     * Собирает поток форматирования одной дорожки со стандартной разметкой:
     * промежутки, метка IAM и заданное число секторов одного размера.
     */
    private static byte[] buildTrack(final int c,
                                     final int h,
                                     final int firstR,
                                     final int count,
                                     final int nCode,
                                     final int dataMark,
                                     final int[] dataCrcOverride) {

        final TrackStream ts = new TrackStream();
        ts.fill(0x4E, 80);
        ts.sync();
        ts.raw(0xF6); ts.raw(0xF6); ts.raw(0xF6); ts.raw(0xFC); // Метка IAM
        ts.fill(0x4E, 50);
        final int size = 128 << (nCode & 0x03);
        for (int i = 0; i < count; i++) {
            final int r = firstR + i;
            ts.sync();
            ts.header(c, h, r, nCode, null);
            ts.fill(0x4E, 22);
            ts.sync();
            ts.data(dataMark, testData(r, size), dataCrcOverride);
            ts.fill(0x4E, 84);
        }
        return ts.toByteArray();
    }

    private static void check(final boolean condition, final String name) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.out.printf("FAILED: %s%n", name);
        }
    }

    /**
     * Вся последовательность проверок модели FDI: общая для main() и прогона под JUnit.
     *
     * @throws Exception если временный каталог или образ не создаются
     */
    private static void runChecks() throws Exception {
        final Path dir = Files.createTempDirectory("spmx_fdi_test");

        try {
            // =-=-=-= 1. Пустой образ и отказ для чужого файла =-=-=-
            final File blankFile = dir.resolve("blank.fdi").toFile();
            FloppyDiskImage.createBlankFdi(blankFile);
            check(blankFile.length() < 2048, "Пустой FDI весит чуть больше килобайта");

            final FloppyDiskImage blank = new FloppyDiskImage(blankFile);
            check((blank.getCylinders() == 80) && (blank.getHeads() == 2), "Пустой FDI объявляет 80x2");
            boolean allEmpty = true;
            for (int c = 0; c < 80; c++) {
                for (int h = 0; h < 2; h++) {
                    final FloppyDiskImage.Track track = blank.getTrack(c, h);
                    if (track != null) {
                        allEmpty &= track.sectors.isEmpty();
                    }
                }
            }
            check(allEmpty, "Все дорожки пустого образа без секторов");

            final File garbage = dir.resolve("garbage.bin").toFile();
            Files.write(garbage.toPath(), new byte[]{0x00, 0x01, 0x02, 0x03});
            boolean rejected = false;
            try {
                new FloppyDiskImage(garbage);
            } catch (IOException _) {
                rejected = true;
            }
            check(rejected, "Файл без сигнатуры FDI отвергается");

            // =-=-=-= 2. Форматирование штатной утилитой: 5 секторов по 1024 =-=-=-
            final byte[] stdRaw = buildTrack(0, 0, 1, 5, 3, 0xFB, null);
            final List<Sector> stdSectors = FloppyDiskImage.parseMfmTrack(stdRaw, stdRaw.length);
            check(stdSectors.size() == 5, "Разобрано пять секторов");
            boolean ok = true;
            for (int i = 0; i < 5; i++) {
                final Sector sector = stdSectors.get(i);
                ok &= (sector.number == (i + 1)) && (sector.cylinder == 0) && (sector.head == 0)
                      && (sector.getSize() == 1024) && sector.crcOk && !sector.deleted && !sector.noData
                      && Arrays.equals(sector.data, testData(i + 1, 1024));
            }
            check(ok, "Заголовки, размеры, CRC и данные пяти секторов корректны");

            // =-=-=-= 3. Переформатирование в другую геометрию с расширением цилиндров =-=-=-
            final FloppyDiskImage image = new FloppyDiskImage(blankFile);
            final byte[] raw512 = buildTrack(0, 1, 1, 9, 2, 0xFB, null);
            final byte[] raw256 = buildTrack(82, 0, 1, 3, 1, 0xFB, null);
            image.replaceTrack(0, 0, FloppyDiskImage.parseMfmTrack(stdRaw, stdRaw.length));
            image.replaceTrack(0, 1, FloppyDiskImage.parseMfmTrack(raw512, raw512.length));
            image.replaceTrack(82, 0, FloppyDiskImage.parseMfmTrack(raw256, raw256.length));
            check(image.getCylinders() == 83, "Форматирование за границей расширяет геометрию");

            final File savedFile = dir.resolve("formatted.fdi").toFile();
            Files.copy(blankFile.toPath(), savedFile.toPath());
            final FloppyDiskImage forSave = new FloppyDiskImage(savedFile);
            forSave.replaceTrack(0, 0, FloppyDiskImage.parseMfmTrack(stdRaw, stdRaw.length));
            forSave.replaceTrack(0, 1, FloppyDiskImage.parseMfmTrack(raw512, raw512.length));
            forSave.replaceTrack(82, 0, FloppyDiskImage.parseMfmTrack(raw256, raw256.length));
            forSave.saveIfDirty();

            final FloppyDiskImage reloaded = new FloppyDiskImage(savedFile);
            check((reloaded.getCylinders() == 83) && (reloaded.getHeads() == 2), "Сохранённая геометрия восстановилась");
            final List<Sector> back0 = Optional.ofNullable(reloaded.getTrack(0, 0)).map(track -> track.sectors).orElse(List.of());
            final List<Sector> back1 = Optional.ofNullable(reloaded.getTrack(0, 1)).map(track -> track.sectors).orElse(List.of());
            final List<Sector> back2 = Optional.ofNullable(reloaded.getTrack(82, 0)).map(track -> track.sectors).orElse(List.of());
            check((back0.size() == 5) && (back0.get(0).getSize() == 1024) && back0.get(0).crcOk
                    && Arrays.equals(back0.get(4).data, testData(5, 1024)), "Дорожка 5x1024 перезагрузилась");
            check((back1.size() == 9) && (back1.get(8).getSize() == 512)
                    && Arrays.equals(back1.get(8).data, testData(9, 512)), "Дорожка 9x512 перезагрузилась");
            check((back2.size() == 3) && (back2.get(0).getSize() == 256)
                    && Arrays.equals(back2.get(2).data, testData(3, 256)), "Дорожка 3x256 перезагрузилась");

            // =-=-=-= 4. Очистка дорожки, битая CRC, удалённые данные, сектор без данных =-=-=-
            final byte[] gapsOnly = new byte[2000];
            Arrays.fill(gapsOnly, (byte) 0x4E);
            check(FloppyDiskImage.parseMfmTrack(gapsOnly, gapsOnly.length).isEmpty(),
                    "Поток без адресных меток даёт пустую дорожку");
            forSave.replaceTrack(1, 0, FloppyDiskImage.parseMfmTrack(gapsOnly, gapsOnly.length));
            forSave.saveIfDirty();
            final FloppyDiskImage.Track track = new FloppyDiskImage(savedFile).getTrack(1, 0);
            if (track != null) {
                check(track.sectors.isEmpty(), "Очищенная дорожка остаётся пустой после сохранения");
            }

            final int[] wrongCrc = {0x11, 0x22};
            final byte[] badCrcRaw = buildTrack(2, 0, 1, 1, 1, 0xFB, wrongCrc);
            final List<Sector> badCrcSectors = FloppyDiskImage.parseMfmTrack(badCrcRaw, badCrcRaw.length);
            check((badCrcSectors.size() == 1) && !badCrcSectors.getFirst().crcOk
                            && Arrays.equals(badCrcSectors.getFirst().data, testData(1, 256)),
                    "Сектор с намеренно испорченной CRC сохраняется с признаком ошибки");

            final byte[] deletedRaw = buildTrack(2, 0, 1, 1, 1, 0xF8, null);
            final List<Sector> delSectors = FloppyDiskImage.parseMfmTrack(deletedRaw, deletedRaw.length);
            check((delSectors.size() == 1) && delSectors.getFirst().deleted && delSectors.getFirst().crcOk,
                    "Метка удалённых данных даёт признак deleted при верной CRC");

            final TrackStream noDataTs = new TrackStream();
            noDataTs.sync();
            noDataTs.header(3, 0, 1, 1, null);
            noDataTs.fill(0x4E, 40);
            noDataTs.sync();
            noDataTs.header(3, 0, 2, 1, null);
            noDataTs.fill(0x4E, 40);
            final byte[] noDataRaw = noDataTs.toByteArray();
            final List<Sector> noDataSectors = FloppyDiskImage.parseMfmTrack(noDataRaw, noDataRaw.length);
            check((noDataSectors.size() == 2) && noDataSectors.get(0).noData && noDataSectors.get(1).noData,
                    "Заголовки без маркера данных дают секторы 'без данных'");

            // =-=-=-= 5. Защищённый от записи образ не перезаписывается =-=-=-
            final File roFile = dir.resolve("ro.fdi").toFile();
            Files.copy(savedFile.toPath(), roFile.toPath());
            final byte[] roBefore = Files.readAllBytes(roFile.toPath());
            check(roFile.setReadOnly(), "Тестовый файл переведён в режим только чтение");

            final FloppyDiskImage roImage = new FloppyDiskImage(roFile);
            check(roImage.isReadOnly(), "Образ без права записи открывается только для чтения");
            roImage.replaceTrack(5, 0, FloppyDiskImage.parseMfmTrack(stdRaw, stdRaw.length));
            roImage.saveIfDirty();
            check(Arrays.equals(roBefore, Files.readAllBytes(roFile.toPath())), "Чтение защищённого файла не меняет его");

            // Нетронутый образ не сериализуется заново
            final File untouchedFile = dir.resolve("untouched.fdi").toFile();
            Files.copy(blankFile.toPath(), untouchedFile.toPath());
            final FloppyDiskImage untouched = new FloppyDiskImage(untouchedFile);
            final long mtimeBefore = Files.getLastModifiedTime(untouchedFile.toPath()).toMillis();
            Thread.sleep(1100L);
            untouched.saveIfDirty();
            check(Files.getLastModifiedTime(untouchedFile.toPath()).toMillis() == mtimeBefore,
                    "Образ без изменений не перезаписывается");
            check(untouchedFile.setWritable(true), "Тестовый файл возвращён в режим записи");

            // =-=-=-= 6. Поиск секторов и конец цепочки =-=-=-
            final List<Sector> chain = Optional.ofNullable(reloaded.getTrack(0, 0)).map(t -> t.sectors).orElse(List.of());
            boolean chainOk = true;
            for (int r = 1; r <= 5; r++) {
                boolean found = false;
                for (final Sector sector : chain) {
                    found |= (sector.cylinder == 0) && (sector.number == r);
                }
                chainOk &= found;
            }
            boolean sixthFound = false;
            for (final Sector sector : chain) {
                sixthFound |= (sector.number == 6);
            }
            check(chainOk && !sixthFound, "Многосекторная цепочка обрывается за последним сектором дорожки");

            // =-=-=-= 7. Контрольная сумма CRC-16 CCITT =-=-=-
            check(FloppyDiskImage.crc16("123456789".getBytes(), 0, 9) == 0x29B1,
                    "CRC-16 CCITT совпадает с эталонным значением");
        } finally {
            // Чистим временные файлы за собой
            final File[] files = dir.toFile().listFiles();
            if (files != null) {
                for (final File file : files) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.toFile().delete();
        }

        System.out.printf("passed=%d failed=%d%n", passed, failed);
    }

    /**
     * Точка входа: тот же прогон, что и прежде.
     *
     * @param args не используются
     * @throws Exception если проверка не прошла
     */
    static void main(final String[] args) throws Exception {
        runChecks();
    }

    /**
     * Прогон под JUnit: те же проверки, любая неудача даёт AssertionError.
     *
     * @throws Exception если проверка не прошла
     */
    @Test
    void selfChecksPass() throws Exception {
        runChecks();
        assertEquals(0, failed);
    }
}
