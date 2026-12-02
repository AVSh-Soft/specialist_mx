package ru.avsh.specialist.mx.utils;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Образ дискеты в контейнерном формате FDI (Formatted Disk Image, эмулятор UKV Spectrum Debugger).
 *
 * <p>В отличие от линейного образа ODI, файл FDI хранит не посекторный дамп, а заголовок
 * с геометрией (цилиндры, стороны), таблицу дорожек с дескрипторами секторов
 * (C, H, R, N, флаги, смещения) и область данных. Геометрия может быть любой — образ
 * читается целиком в память, свободно перестраивается командой "Запись дорожки"
 * (переформатирование на лету) и сериализуется обратно при извлечении диска.</p>
 *
 * <p>Потокобезопасность: команды контроллера НГМД и сохранение файла идут с разных потоков,
 * поэтому изменения структуры дорожек и сериализация выполняются под внутренней блокировкой;
 * содержимое сектора во время передачи данных не защищается — та же модель гонок,
 * что у прямого доступа к файлу в FloppyDiskController.</p>
 *
 * @author GigaCode
 */
public final class FloppyDiskImage {
    /**
     * Механический предел шага головки дисковода: запас под форматы на 80–84 дорожек.
     * Дорожки за объявленной в образе геометрией появляются только через переформатирование.
     */
    public static final int MAX_TRACKS = 86;
    /** Число сторон у дисковода. */
    public static final int MAX_HEADS  =  2;

    // Биты флагов сектора в дескрипторе FDI
    private static final int FLAG_DELETED = 0x40; // Метка удалённых данных (0xF8 вместо 0xFB)
    private static final int FLAG_NO_DATA = 0x80; // Сектор без области данных (защиты от копирования)

    // Спецкоды потока "Запись дорожки" в режиме MFM
    private static final int CODE_SYNC_A1   = 0xF5; // Три синхробайта 0xA1 с нарушением синхронизации
    private static final int CODE_ID_MARK   = 0xFE; // Адресная метка заголовка (ID AM)
    private static final int CODE_DATA_MARK = 0xFB; // Метка обычных данных (Data AM)
    private static final int CODE_DEL_MARK  = 0xF8; // Метка удалённых данных (Deleted Data AM)
    private static final int CODE_CRC       = 0xF7; // Вместо байта записываются 2 байта CRC

    private static final byte[] FDI_SIGN = {'F', 'D', 'I'};

    private final Object fLock = new Object();

    private final File    fFile        ;
    private final byte[]  fAddInfo     ;
    private final String  fDescription ;
    private final boolean fWriteProtect; // Значение флага защиты из заголовка файла
    private final boolean fReadOnly    ; // Файл недоступен для записи или в заголовке стоит защита

    private final Track[][] fTracks = new Track[MAX_TRACKS][MAX_HEADS];

    private volatile boolean fDirty    ;
    private volatile int     fCylinders;
    private volatile int     fHeads    ;

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Сектор дорожки: заголовок (C, H, R, N), признаки и данные.
     * Поля открыты для контроллера НГМД и самопроверки — модель внутренняя, мутирует сам контроллер.
     */
    public static final class Sector {
        public int     cylinder; // C - номер цилиндра в заголовке сектора
        public int     head    ; // H - номер стороны в заголовке сектора
        public int     number  ; // R - номер сектора в заголовке
        public int     sizeCode; // N - код размера сектора: 0=128, 1=256, 2=512, 3=1024 (младшие 2 бита)
        public boolean deleted ; // Метка удалённых данных
        public boolean crcOk   ; // Контрольная сумма заголовка и данных корректна
        public boolean noData  ; // Заголовок без области данных
        public byte[]  data    ; // Данные сектора

        /**
         * Возвращает размер данных сектора.
         *
         * @return размер в байтах.
         */
        public int getSize() {
            return 128 << (sizeCode & 0x03);
        }
    }

    /**
     * Дорожка образа: секторы в порядке следования по кругу диска.
     */
    public static final class Track {
        public final List<Sector> sectors = new ArrayList<>();
        public int readAddrIdx; // Указатель очередного сектора для команды "Чтение адреса"
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Загружает образ FDI целиком в память (файловый дескриптор сразу закрывается).
     *
     * @param file файл образа диска
     * @throws IOException файл не читается или не является образом FDI
     */
    public FloppyDiskImage(@NotNull final File file) throws IOException {
        fFile = file;

        final byte[] raw = Files.readAllBytes(file.toPath());
        if ((raw.length < 14) || (raw[0] != FDI_SIGN[0]) || (raw[1] != FDI_SIGN[1]) || (raw[2] != FDI_SIGN[2])) {
            throw new IOException(String.format("Образ диска: \"%s\" не является образом FDI!", file.getName()));
        }
        final ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        fWriteProtect = raw[3] != 0;
        // Объявленная геометрия ограничивается физическими возможностями дисковода
        fCylinders = Math.min(Math.max(buf.getShort(4) & 0xFFFF, 1), MAX_TRACKS);
        fHeads     = Math.min(Math.max(buf.getShort(6) & 0xFFFF, 1), MAX_HEADS );
        final int descOffset = buf.getShort( 8) & 0xFFFF;
        final int dataOffset = buf.getShort(10) & 0xFFFF;
        final int addInfoLen = buf.getShort(12) & 0xFFFF;

        fAddInfo = (addInfoLen > 0) ? Arrays.copyOfRange(raw, 14, Math.min(14 + addInfoLen, raw.length)) : new byte[0];

        String description = "";
        if ((descOffset > 0) && (descOffset < raw.length) && (descOffset < dataOffset)) {
            int end = descOffset;
            while ((end < raw.length) && (raw[end] != 0)) {
                end++;
            }
            // ISO-8859-1 вместо US-ASCII: байты описания переносятся в файл без изменений
            description = new String(raw, descOffset, end - descOffset, StandardCharsets.ISO_8859_1);
        }
        fDescription = description;

        for (final Track[] row : fTracks) {
            for (int head = 0; head < MAX_HEADS; head++) {
                row[head] = new Track();
            }
        }

        // Таблица дорожек: последовательно для каждой пары (цилиндр, сторона)
        int pos = 14 + fAddInfo.length;
        for (int cyl = 0; (cyl < fCylinders) && ((pos + 7) <= raw.length); cyl++) {
            for (int head = 0; (head < fHeads) && ((pos + 7) <= raw.length); head++) {
                final long trkOffset = buf.getInt(pos) & 0xFFFF_FFFFL;
                final int  secCount  = raw[pos + 6] & 0xFF;
                pos += 7;

                final Track track = fTracks[cyl][head];
                for (int sec = 0; (sec < secCount) && ((pos + 7) <= raw.length); sec++) {
                    final Sector sector = new Sector();
                    sector.cylinder = raw[pos    ] & 0xFF;
                    sector.head     = raw[pos + 1] & 0xFF;
                    sector.number   = raw[pos + 2] & 0xFF;
                    sector.sizeCode = raw[pos + 3] & 0xFF;
                    final int flags     = raw[pos + 4] & 0xFF;
                    final int secOffset = buf.getShort(pos + 5) & 0xFFFF;
                    pos += 7;

                    sector.deleted = (flags & FLAG_DELETED) != 0;
                    sector.noData  = (flags & FLAG_NO_DATA) != 0;
                    sector.crcOk   = (flags & (1 << (sector.sizeCode & 0x03))) != 0;
                    sector.data    = new byte[sector.getSize()];
                    final long absPos = dataOffset + trkOffset + secOffset;
                    // Обрезанный или выходящий за файл сектор не читается: считаем его без данных
                    if (!sector.noData && ((absPos + sector.data.length) <= raw.length)) {
                        System.arraycopy(raw, (int) absPos, sector.data, 0, sector.data.length);
                    } else {
                        sector.crcOk = false;
                    }
                    track.sectors.add(sector);
                }
            }
        }

        fReadOnly = fWriteProtect || !file.canWrite();
    }

    /**
     * Проверяет файл на признак формата FDI (сигнатура "FDI" в начале файла).
     *
     * @param file проверяемый файл
     * @return true - файл начинается с сигнатуры "FDI".
     */
    public static boolean isFdi(@NotNull final File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            return (raf.read() == FDI_SIGN[0]) && (raf.read() == FDI_SIGN[1]) && (raf.read() == FDI_SIGN[2]);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Создаёт пустой (неформатированный) образ FDI: 80 цилиндров, 2 стороны,
     * все дорожки без секторов. Геометрия появится в файле после форматирования.
     *
     * @param file целевой файл образа
     * @throws IOException ошибка записи файла
     */
    public static void createBlankFdi(@NotNull final File file) throws IOException {
        final int cylinders = 80;
        final int heads     =  2;
        final byte[] desc   = "Specialist MX blank diskette\0".getBytes(StandardCharsets.ISO_8859_1);

        final int tableSize  = cylinders * heads * 7;  // По 7 байт на дорожку (без секторов)
        final int descOffset = 14 + tableSize;

        final ByteBuffer buf = ByteBuffer.allocate(descOffset + desc.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(FDI_SIGN).put((byte) 0);                                     // Защита записи снята
        buf.putShort((short) cylinders).putShort((short) heads);
        buf.putShort((short) descOffset).putShort((short) (descOffset + desc.length));
        buf.putShort((short) 0);                                             // Дополнительный заголовок отсутствует
        buf.put(new byte[tableSize]);                                        // Все дорожки пустые
        buf.put(desc);
        Files.write(file.toPath(), buf.array());
    }

    /**
     * Считает CRC-16 CCITT (полином 0x1021, начальное значение 0xFFFF) -
     * ту же, что использует КР1818ВГ93 для адресных меток и данных.
     *
     * @param data   буфер данных
     * @param offset смещение в буфере
     * @param length длина участка
     * @return значение CRC.
     */
    public static int crc16(final byte[] data, final int offset, final int length) {
        int crc = 0xFFFF;
        for (int idx = 0; idx < length; idx++) {
            crc ^= (data[offset + idx] & 0xFF) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc & 0x8000) == 0) ? (crc << 1) : ((crc << 1) ^ 0x1021);
            }
        }
        return crc & 0xFFFF;
    }

    /**
     * Разбирает поток байтов, принятый командой "Запись дорожки", в список секторов.
     *
     * <p>Ищутся заголовки вида {@code F5 F5 F5 FE C H R N [CRC]}, за которыми в пределах
     * промежутка ищутся данные {@code F5 F5 F5 FB|F8 ... [CRC]}. Спецкод 0xF7 означает
     * "контрольную сумму считает контроллер"; два готовых байта сверяются с расчётом -
     * так сохраняются секторы с намеренно испорченной CRC. Заголовок без маркера данных
     * даёт сектор с признаком "без данных", поток без единого заголовка - пустую дорожку.</p>
     *
     * @param raw    буфер потока от процессора
     * @param length число реально принятых байтов
     * @return список секторов дорожки (пустой, если заголовков нет).
     */
    @NotNull
    public static List<Sector> parseMfmTrack(final byte[] raw, final int length) {
        final List<Sector> result = new ArrayList<>();
        int idx = 0;
        while ((idx + 9) < length) { // Минимальный заголовок: F5 F5 F5 FE C H R N F7
            if ((raw[idx] != (byte) CODE_SYNC_A1) || (raw[idx + 1] != (byte) CODE_SYNC_A1)
                    || (raw[idx + 2] != (byte) CODE_SYNC_A1) || (raw[idx + 3] != (byte) CODE_ID_MARK)) {
                idx++;
                continue;
            }

            final Sector sector = new Sector();
            sector.cylinder = raw[idx + 4] & 0xFF;
            sector.head     = raw[idx + 5] & 0xFF;
            sector.number   = raw[idx + 6] & 0xFF;
            sector.sizeCode = raw[idx + 7] & 0xFF;
            final int size = sector.getSize();
            // CRC считается по A1 A1 A1 FE C H R N - от трёх синхробайтов, а не от спецкода 0xF5
            final byte[] idCrcBuf = {(byte) 0xA1, (byte) 0xA1, (byte) 0xA1, (byte) CODE_ID_MARK,
                                     raw[idx + 4], raw[idx + 5], raw[idx + 6], raw[idx + 7]};
            final int idCrcExpected = crc16(idCrcBuf, 0, idCrcBuf.length);

            // После N идёт спецкод 0xF7 ("CRC генерирует контроллер") либо два готовых байта
            int pos = idx + 8;
            if ((pos < length) && (raw[pos] == (byte) CODE_CRC)) {
                sector.crcOk = true;
                pos += 1;
            } else if (((pos + 1) < length) && ((((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF)) == idCrcExpected)) {
                sector.crcOk = true;
                pos += 2;
            } else {
                sector.crcOk = false;
                pos += 2;
            }

            // Поиск маркера данных в пределах межсекторного промежутка до следующего заголовка
            final int limit = Math.min(pos + 63, length - 4);
            Sector found = null;
            for (int scan = pos; scan <= limit; scan++) {
                if ((raw[scan] != (byte) CODE_SYNC_A1) || (raw[scan + 1] != (byte) CODE_SYNC_A1)
                        || (raw[scan + 2] != (byte) CODE_SYNC_A1)) {
                    continue;
                }
                final int mark = raw[scan + 3] & 0xFF;
                if (mark == CODE_ID_MARK) {
                    break; // Следующий заголовок: у текущего данных нет
                }
                if ((mark != CODE_DATA_MARK) && (mark != CODE_DEL_MARK)) {
                    continue;
                }

                final int dataStart = scan + 4;
                if ((dataStart + size) > length) {
                    break; // Хвост сектора обрезан индексным импульсом - сектор битый
                }
                final byte[] data = Arrays.copyOfRange(raw, dataStart, dataStart + size);
                // CRC данных считается по A1 A1 A1 [FB|F8] и телу сектора
                final byte[] dataCrcBuf = new byte[4 + size];
                dataCrcBuf[0] = (byte) 0xA1;
                dataCrcBuf[1] = (byte) 0xA1;
                dataCrcBuf[2] = (byte) 0xA1;
                dataCrcBuf[3] = (byte) mark;
                System.arraycopy(raw, dataStart, dataCrcBuf, 4, size);
                final int dataCrcExpected = crc16(dataCrcBuf, 0, dataCrcBuf.length);

                int after = dataStart + size;
                final boolean dataCrcOk;
                if ((after < length) && (raw[after] == (byte) CODE_CRC)) {
                    dataCrcOk = true;
                    after += 1;
                } else if (((after + 1) < length)
                        && ((((raw[after] & 0xFF) << 8) | (raw[after + 1] & 0xFF)) == dataCrcExpected)) {
                    dataCrcOk = true;
                    after += 2;
                } else {
                    dataCrcOk = false;
                    after += 2;
                }

                sector.deleted = (mark == CODE_DEL_MARK);
                sector.noData  = false;
                sector.data    = data;
                sector.crcOk   = sector.crcOk && dataCrcOk;
                found = sector;
                idx = after;
                break;
            }

            if (found == null) {
                // Заголовок без области данных (защита от копирования или сбой форматирования)
                sector.noData = true;
                sector.data   = new byte[size];
                idx = pos;
            }
            result.add(sector);
        }
        return result;
    }

    /**
     * Возвращает дорожку образа.
     *
     * @param cylinder цилиндр
     * @param head     сторона
     * @return дорожка или null, если позиция за физическим пределом дисковода.
     */
    @Nullable
    public Track getTrack(final int cylinder, final int head) {
        if ((cylinder < 0) || (cylinder >= MAX_TRACKS) || (head < 0) || (head >= MAX_HEADS)) {
            return null;
        }
        return fTracks[cylinder][head];
    }

    /**
     * Заменяет содержимое дорожки результатом разбора "Записи дорожки".
     * Если дорожка лежит за объявленной геометрией, геометрия образа расширяется.
     *
     * @param cylinder цилиндр
     * @param head     сторона
     * @param sectors  новые секторы дорожки (возможно, пустой список - дорожка очищается)
     */
    public void replaceTrack(final int cylinder, final int head, @NotNull final List<Sector> sectors) {
        synchronized (fLock) {
            final Track track = getTrack(cylinder, head);
            if (track == null) {
                return;
            }
            if (cylinder >= fCylinders) {
                fCylinders = cylinder + 1;
            }
            if (head >= fHeads) {
                fHeads = head + 1;
            }
            track.sectors.clear();
            track.sectors.addAll(sectors);
            track.readAddrIdx = 0;
            fDirty = true;
        }
    }

    /**
     * Помечает образ изменённым после записи сектора командами Type II.
     */
    public void markDirty() {
        fDirty = true;
    }

    /**
     * Возвращает признак "диск только для чтения" (файл без права записи или защита в заголовке).
     *
     * @return true - запись запрещена.
     */
    public boolean isReadOnly() {
        return fReadOnly;
    }

    /**
     * Возвращает текущее число цилиндров образа (растёт при форматировании за границу).
     *
     * @return число цилиндров.
     */
    public int getCylinders() {
        return fCylinders;
    }

    /**
     * Возвращает текущее число сторон образа.
     *
     * @return число сторон.
     */
    public int getHeads() {
        return fHeads;
    }

    /**
     * Сохраняет изменённый образ в файл (заголовок, таблица дорожек, описание, данные).
     * Файл не трогается, если изменений не было. Запись идёт во временный файл с заменой,
     * чтобы сбой не оставил после себя обрезанный образ.
     *
     * @throws IOException ошибка записи файла
     */
    public void saveIfDirty() throws IOException {
        if (!fDirty || fReadOnly) {
            return;
        }
        synchronized (fLock) {
            if (!fDirty) {
                return;
            }
            final Path tmpPath = fFile.toPath().resolveSibling(fFile.getName().concat(".tmp"));
            final Path dstPath = fFile.toPath();
            Files.write(tmpPath, serialize());
            Files.move(tmpPath, dstPath, StandardCopyOption.REPLACE_EXISTING);
            fDirty = false;
        }
    }

    /**
     * Собирает файл образа: 14-байтовый заголовок, таблица дорожек и секторов с пересчитанными
     * смещениями, текстовое описание и область данных.
     *
     * @return содержимое файла образа.
     */
    private byte[] serialize() {
        int tableSize = 0;
        int dataSize  = 0;
        for (int cyl  = 0; cyl < fCylinders; cyl++) {
            for (int head = 0; head < fHeads; head++) {
                tableSize += 7;
                for (final Sector sector : fTracks[cyl][head].sectors) {
                    tableSize += 7;
                    if (!sector.noData) {
                        dataSize += sector.getSize();
                    }
                }
            }
        }

        // Пустое описание не занимает места: смещения данных и описания совпадают
        final byte[] desc = fDescription.isEmpty()
                ? new byte[0]
                : (fDescription + "\0").getBytes(StandardCharsets.ISO_8859_1);
        final int descOffset = 14 + fAddInfo.length + tableSize;
        final int dataOffset = descOffset + desc.length;

        final ByteBuffer buf = ByteBuffer.allocate(dataOffset + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(FDI_SIGN).put((byte) (fWriteProtect ? 1 : 0));
        buf.putShort((short) fCylinders).putShort((short) fHeads);
        buf.putShort((short) descOffset).putShort((short) dataOffset);
        buf.putShort((short) fAddInfo.length).put(fAddInfo);

        // Таблица дорожек: базовые смещения - от начала области данных, смещения секторов - от начала данных дорожки
        int trkOffset = 0;
        for (int cyl = 0; cyl < fCylinders; cyl++) {
            for (int head = 0; head < fHeads; head++) {
                final Track track = fTracks[cyl][head];
                buf.putInt(trkOffset).putShort((short) 0).put((byte) track.sectors.size());
                int secOffset = 0;
                for (final Sector sector : track.sectors) {
                    int flags = sector.crcOk ? (1 << (sector.sizeCode & 0x03)) : 0;
                    if (sector.deleted) {
                        flags |= FLAG_DELETED;
                    }
                    if (sector.noData) {
                        flags |= FLAG_NO_DATA;
                    }
                    buf.put((byte) sector.cylinder).put((byte) sector.head)
                       .put((byte) sector.number  ).put((byte) sector.sizeCode)
                       .put((byte) flags          ).putShort((short) secOffset);
                    if (!sector.noData) {
                        secOffset += sector.getSize();
                    }
                }
                trkOffset += secOffset;
            }
        }

        buf.put(desc);
        for (int cyl = 0; cyl < fCylinders; cyl++) {
            for (int head = 0; head < fHeads; head++) {
                for (final Sector sector : fTracks[cyl][head].sectors) {
                    if (!sector.noData) {
                        buf.put(sector.data);
                    }
                }
            }
        }
        return buf.array();
    }
}
