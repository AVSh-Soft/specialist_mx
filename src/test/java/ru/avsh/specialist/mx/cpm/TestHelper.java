package ru.avsh.specialist.mx.cpm;

import org.jetbrains.annotations.NotNull;
import ru.avsh.specialist.mx.units.CpuI8080;
import ru.avsh.specialist.mx.units.CpuZ80;
import ru.avsh.specialist.mx.units.memory.MemoryManager;
import ru.avsh.specialist.mx.units.memory.units.SimpleMemory;
import ru.avsh.specialist.mx.units.types.CpuCore;

import java.io.InputStream;
import java.net.URL;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public final class TestHelper {
    /**
     * Адрес входа BDOS (слово в 0006) в режиме виртуального диска.
     */
    private static final int BDOS_BASE = 0xF600;

    /**
     * База таблицы биоса biosV1.6 (слово в 0001): wboot..listst, 15 входов по 3 байта.
     */
    private static final int BIOS_TABLE_BASE = 0xFA00;
    private static final int BIOS_TABLE_SIZE = 15 * 3;

    private TestHelper() {
        //
    }

    /**
     * Загружает и выполняет тестовую CP/M-программу.
     *
     * @param isZ80       true, если процессор Z80, иначе I8080
     * @param cpmProgName тестовую CP/M-программа
     * @param timeout     тайм-аут, который не должна превысить исполняемая программа
     * @return содержимое текстового буфера, сформированного CP/M-программой
     */
    public static String loadAndExecuteCpmProg(final boolean isZ80,
                                               final @NotNull String cpmProgName,
                                               final @NotNull Duration timeout) {
        return loadAndExecuteCpmProg(isZ80, cpmProgName, timeout, "");
    }

    /**
     * Загружает и выполняет тестовую CP/M-программу, передавая ей командную строку.
     * <p>
     * CP/M размещает хвост команды в DMA-буфере по адресу 0x0080: в первом байте длина,
     * далее текст, завершённый символом CR. Многие тесты (например, z80type) показывают
     * подробности только при наличии ключа, поэтому без такого хвоста их вывод неполон.
     *
     * @param isZ80       true, если процессор Z80, иначе I8080
     * @param cpmProgName тестовая CP/M-программа
     * @param timeout     тайм-аут, который не должна превысить исполняемая программа
     * @param commandTail хвост командной строки без имени программы (например, {@code "/D"});
     *                    пустая строка — программа запускается без параметров
     * @return содержимое текстового буфера, сформированного CP/M-программой
     */
    public static String loadAndExecuteCpmProg(final boolean isZ80,
                                               final @NotNull String cpmProgName,
                                               final @NotNull Duration timeout,
                                               final @NotNull String commandTail) {
        return loadAndExecuteCpmProg(isZ80, cpmProgName, timeout, commandTail, null);
    }

    /**
     * Загружает и выполняет тестовую CP/M-программу с виртуальным диском.
     * <p>
     * Нулевая страница строится полностью: слово в 0001 — база таблицы биоса biosV1.6
     * (15 входов по 3 байта на 0xFA00), слово в 0006 — вход BDOS (0xF600); обращения к
     * биосу и BDOS перехватываются до исполнения. Программа не должна размещать свои
     * данные по адресам входа BDOS и таблицы биоса.
     * <p>
     * Дисковые функции BDOS работают поверх карты {@code diskFiles}: ключ — имя файла
     * в форме вызывающего, при сопоставлении с FCB оно нормализуется к CP/M 8.3 без
     * учёта регистра. Поддержан последовательный доступ записями по 128 байт:
     * 13 (сброс), 14 (выбор диска), 15 (открытие), 16 (закрытие), 20 (чтение),
     * 21 (запись), 22 (создание), 26 (DMA); попутно отвечают и служебные 10, 11, 12,
     * 25, 31, 32. Экстенты каталога CP/M не моделируются — файл ограничен 128 записями
     * (16 КБ), чего достаточно для тестовых трансляторов и пробников.
     *
     * @param isZ80       true, если процессор Z80, иначе I8080
     * @param cpmProgName тестовая CP/M-программа
     * @param timeout     тайм-аут, который не должна превысить исполняемая программа
     * @param commandTail хвост командной строки без имени программы (например, {@code "/D"});
     *                    пустая строка — программа запускается без параметров
     * @param diskFiles   карта «имя файла -> содержимое»: исходные файлы программа читает,
     *                    созданные и изменённые ею файлы попадают обратно в эту же карту
     *                    (новые файлы — под именем в форме 8.3)
     * @return содержимое текстового буфера, сформированного CP/M-программой
     */
    public static String loadAndExecuteCpmProg(final boolean isZ80,
                                               final @NotNull String cpmProgName,
                                               final @NotNull Duration timeout,
                                               final @NotNull String commandTail,
                                               final Map<String, byte[]> diskFiles) {

        final int start = 0x0100;
        final MemoryManager memory = new MemoryManager();
        memory.addMemoryUnit(0, new SimpleMemory(0x1_0000));

        final CpuCore cpu = isZ80
                ? new CpuZ80(null, memory, null)
                : new CpuI8080(null, memory, null);
        cpu.setActive(true);

        final URL url = TestHelper.class.getResource("/" + cpmProgName);
        if (url != null) {
            assertDoesNotThrow(() -> {
                try (final InputStream is = url.openStream()) {
                    final int available = is.available();
                    for (int i = 0; i < available; i++) {
                        memory.writeByte(i + start, is.read());
                    }
                }
            });
        } else {
            fail("Не удалось загрузить файл: " + cpmProgName);
        }

        cpu.setCommonRegPair(9, start);

        final CpmDisk disk = (diskFiles == null) ? null : new CpmDisk(diskFiles);
        memory.writeByte(5, 0xC9); // RET
        if (disk == null) {
            memory.writeByte(6, 0xFF); // SP
            memory.writeByte(7, 0xFF);
        } else {
            // JMP 0000 уходит в первый вход таблицы биоса (WBOOT); слово в 0001 программы
            // вида TASMX читают сами (LD HL,(0001)) и идут в таблицу относительными вызовами.
            memory.writeByte(0x0000, 0xC3);
            memory.writeByte(0x0001, BIOS_TABLE_BASE & 0xFF);
            memory.writeByte(0x0002, (BIOS_TABLE_BASE >> 8) & 0xFF);
            memory.writeByte(0x0006, BDOS_BASE & 0xFF);
            memory.writeByte(0x0007, (BDOS_BASE >> 8) & 0xFF);
            for (int i = 0; i < BIOS_TABLE_SIZE; i++) {
                memory.writeByte((BIOS_TABLE_BASE + i) & 0xFFFF, 0xC9);
            }
        }

        // Хвост командной строки для CP/M: [0x80] — длина, далее текст, затем CR.
        // CP/M добавляет перед текстом пробел, поэтому он идёт в счёт длины.
        final String tail = commandTail.isEmpty()
                ? ""
                : (commandTail.charAt(0) == ' ' ? commandTail : " " + commandTail);
        memory.writeByte(0x0080, tail.length());
        for (int i = 0; i < tail.length(); i++) {
            memory.writeByte(0x0081 + i, tail.charAt(i));
        }
        memory.writeByte(0x0081 + tail.length(), 0x0D);

        final StringBuffer stringBuffer = new StringBuffer();
        assertTimeoutPreemptively(timeout, () -> {
            while (true) {
                // Одна команда CPU
                while (!cpu.cycle()) {
                    //
                }
                final int pc = cpu.getCommonRegPair(9) & 0xFFFF;
                // Выход из BDOS
                if (pc == 0) {
                    break;
                }
                if ((disk != null) && (pc >= BIOS_TABLE_BASE) && (pc < BIOS_TABLE_BASE + BIOS_TABLE_SIZE)) {
                    if (callBios(cpu, stringBuffer, disk, (pc - BIOS_TABLE_BASE) / 3)) {
                        break;
                    }
                } else if ((pc == 5) && callBDOS(cpu, memory, stringBuffer, disk)) {
                    break;
                }

            }
        });
        if (disk != null) {
            disk.commit();
        }
        return stringBuffer.toString()
                .replace("\n\r", "\n")
                .replaceAll("\\R", "\n");
    }

    private static boolean callBDOS(final @NotNull CpuCore cpu,
                                    final @NotNull MemoryManager memory,
                                    final @NotNull StringBuffer stringBuffer,
                                    final CpmDisk disk) {

        final int bc = cpu.getCommonRegPair(0);
        final int de = cpu.getCommonRegPair(2);
        final int c = bc & 0xFF;

        switch (c) {
            case 0: {
                return true;
            }

            case 1: {
                final int af = cpu.getCommonRegPair(6);
                cpu.setCommonRegPair(6, af & 0xFF | 0x0D00); // Enter
                break;
            }

            case 2: {
                final char value = (char) (de & 0xFF);
                stringBuffer.append(value);
                System.out.print(value);
                break;
            }

            case 9: {
                int adr = de & 0xFFFF;
                int value;
                do {
                    value = memory.readByte(adr++ & 0xFFFF) & 0xFF;
                    if (value != 0x24) {
                        stringBuffer.append((char) value);
                        System.out.print((char) value);
                    }
                }
                while (value != 0x24);
                break;
            }
            default: {
                if (disk != null) {
                    disk.bdos(cpu, memory, c, de & 0xFFFF);
                } else {
                    System.out.println("BDOS: " + c);
                }
            }
        }
        return false;
    }

    /**
     * Вход в таблицу биоса (раскладка biosV1.6: wboot..listst) перехватывается до
     * исполнения planted RET; true — только для WBOOT, прогон завершён.
     */
    private static boolean callBios(final @NotNull CpuCore cpu,
                                    final @NotNull StringBuffer stringBuffer,
                                    final @NotNull CpmDisk disk,
                                    final int slot) {

        final int af = cpu.getCommonRegPair(6) & 0xFFFF;
        switch (slot) {
            case 0: // WBOOT
                return true;

            case 1: // CONST: клавиша не готова
                cpu.setCommonRegPair(6, af & 0xFF);
                break;

            case 2: // CONIN: перевод строки
                stringBuffer.append("\r\n");
                cpu.setCommonRegPair(6, (0x0D << 8) | (af & 0xFF));
                break;

            case 3: { // CONOUT
                final char value = (char) (cpu.getCommonRegPair(0) & 0xFF);
                stringBuffer.append(value);
                System.out.print(value);
                break;
            }

            case 6: // READER: конец файла
                cpu.setCommonRegPair(6, (0x1A << 8) | (af & 0xFF));
                break;

            case 8: // SELDSK: диска нет
                cpu.setCommonRegPair(4, 0);
                break;

            case 11: // SETDMA: адрес в BC
                disk.setDma(cpu.getCommonRegPair(0) & 0xFFFF);
                break;

            case 12: // READ
            case 13: // WRITE
                cpu.setCommonRegPair(6, (0x01 << 8) | (af & 0xFF));
                break;

            default:
                break;
        }
        return false;
    }

    /**
     * Файл, открытый программой через FCB: последовательный доступ записями по 128 байт.
     */
    private static final class OpenFile {

        /**
         * Имя файла в карте вызывающего, под которым байты вернутся после закрытия.
         */
        private String fName;
        private byte[] fData;
        /**
         * Смещение следующего байта последовательного доступа.
         */
        private int fPos;
        /**
         * Счётчик записей для поля CR FCB.
         */
        private int fCr;
    }

    /**
     * Виртуальный диск: дисковые функции BDOS поверх карты «имя -> содержимое».
     */
    private static final class CpmDisk {

        private final Map<String, byte[]> fFiles;
        /**
         * Ключ FCB (11 символов с пробелами) -> имя в карте вызывающего.
         */
        private final Map<String, String> fKeys = new HashMap<>();
        /**
         * Адрес FCB в памяти -> состояние последовательного доступа.
         */
        private final Map<Integer, OpenFile> fOpens = new HashMap<>();

        private int fDma = 0x0080;

        private CpmDisk(final @NotNull Map<String, byte[]> files) {
            fFiles = files;
            for (final String name : files.keySet()) {
                fKeys.put(padCpmName(name), name);
            }
        }

        private void setDma(final int address) {
            fDma = address & 0xFFFF;
        }

        /**
         * Незакрытые программой файлы всё равно отдаются вызывающему.
         */
        private void commit() {
            for (final OpenFile open : fOpens.values()) {
                fFiles.put(open.fName, open.fData);
            }
            fOpens.clear();
        }

        /**
         * Дисковые и строковые функции BDOS сверх консольных: 10, 11, 12, 13, 14, 15,
         * 16, 20, 21, 22, 25, 26, 31, 32. Ошибке открытия соответствует A=FF, концу
         * файла при чтении — A=1.
         */
        private void bdos(final @NotNull CpuCore cpu,
                          final @NotNull MemoryManager memory,
                          final int c,
                          final int de) {

            final int af = cpu.getCommonRegPair(6) & 0xFFFF;
            switch (c) {
                case 10: { // чтение строки консоли: пустой буфер и CR
                    memory.writeByte((de + 1) & 0xFFFF, 0);
                    memory.writeByte((de + 2) & 0xFFFF, 0x0D);
                    cpu.setCommonRegPair(6, af & 0xFF);
                    break;
                }

                case 11: // статус консоли: клавиша не готова
                case 13: // сброс системы дисков
                case 14: // выбор диска: единый пул без разбиения по буквам
                case 25: // вектор активных дисков
                case 31: // адрес DPB не моделируется
                case 32: // номер пользователя
                    cpu.setCommonRegPair(6, af & 0xFF);
                    break;

                case 12: { // версия: CP/M 2.2
                    cpu.setCommonRegPair(4, 0x0022);
                    cpu.setCommonRegPair(0, 0x0022);
                    cpu.setCommonRegPair(6, (af & 0xFF) | 0x2200);
                    break;
                }

                case 15: { // F_OPEN
                    final String key = fcbKey(memory, de);
                    final String name = fKeys.get(key);
                    final byte[] data = (name == null) ? null : fFiles.get(name);
                    if (data == null) {
                        cpu.setCommonRegPair(6, (0xFF << 8) | (af & 0xFF));
                        break;
                    }
                    openFor(de, name, data);
                    memory.writeByte((de + 32) & 0xFFFF, 0);
                    cpu.setCommonRegPair(6, af & 0xFF);
                    break;
                }

                case 22: { // F_MAKE: пустой файл поверх прежнего содержимого
                    final String key = fcbKey(memory, de);
                    String name = fKeys.get(key);
                    if (name == null) {
                        name = unpadCpmName(key);
                        fKeys.put(key, name);
                    }
                    openFor(de, name, new byte[0]);
                    memory.writeByte((de + 32) & 0xFFFF, 0);
                    cpu.setCommonRegPair(6, af & 0xFF);
                    break;
                }

                case 16: { // F_CLOSE
                    final OpenFile open = fOpens.remove(de);
                    if (open == null) {
                        cpu.setCommonRegPair(6, (0xFF << 8) | (af & 0xFF));
                    } else {
                        fFiles.put(open.fName, open.fData);
                        cpu.setCommonRegPair(6, af & 0xFF);
                    }
                    break;
                }

                case 20: { // F_READ
                    final OpenFile open = fOpens.get(de);
                    if (open == null) {
                        cpu.setCommonRegPair(6, (0xFF << 8) | (af & 0xFF));
                        break;
                    }
                    if (open.fPos >= open.fData.length) {
                        cpu.setCommonRegPair(6, (0x01 << 8) | (af & 0xFF));
                        break;
                    }
                    final int chunk = Math.min(128, open.fData.length - open.fPos);
                    for (int i = 0; i < 128; i++) {
                        final int value = (i < chunk) ? (open.fData[open.fPos + i] & 0xFF) : 0x1A;
                        memory.writeByte((fDma + i) & 0xFFFF, value);
                    }
                    open.fPos += 128;
                    open.fCr++;
                    memory.writeByte((de + 32) & 0xFFFF, open.fCr & 0xFF);
                    cpu.setCommonRegPair(6, af & 0xFF);
                    break;
                }

                case 21: { // F_WRITE: файл открывается сам, запись растёт порциями по 128
                    OpenFile open = fOpens.get(de);
                    if (open == null) {
                        final String key = fcbKey(memory, de);
                        String name = fKeys.get(key);
                        if (name == null) {
                            name = unpadCpmName(key);
                            fKeys.put(key, name);
                        }
                        open = openFor(de, name, new byte[0]);
                    }
                    if (open.fPos + 128 > open.fData.length) {
                        final byte[] grown = new byte[open.fPos + 128];
                        System.arraycopy(open.fData, 0, grown, 0, open.fData.length);
                        open.fData = grown;
                    }
                    for (int i = 0; i < 128; i++) {
                        open.fData[open.fPos + i] = (byte) (memory.readByte((fDma + i) & 0xFFFF) & 0xFF);
                    }
                    open.fPos += 128;
                    open.fCr++;
                    memory.writeByte((de + 32) & 0xFFFF, open.fCr & 0xFF);
                    cpu.setCommonRegPair(6, af & 0xFF);
                    break;
                }

                case 26: // SETDMA
                    fDma = de & 0xFFFF;
                    cpu.setCommonRegPair(6, af & 0xFF);
                    break;

                default:
                    System.out.println("BDOS: " + c);
                    break;
            }
        }

        private OpenFile openFor(final int fcbAddr, final String name, final byte[] data) {
            final OpenFile open = fOpens.computeIfAbsent(fcbAddr, k -> new OpenFile());
            open.fName = name;
            open.fData = data;
            open.fPos = 0;
            open.fCr = 0;
            return open;
        }

        /**
         * Имя из FCB (байты 1..11) в форме каталога CP/M: 11 символов, пробелы в хвостах.
         */
        private static String fcbKey(final @NotNull MemoryManager memory, final int fcbAddr) {
            final StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= 11; i++) {
                final int value = memory.readByte((fcbAddr + i) & 0xFFFF) & 0xFF;
                sb.append((char) ((value == 0) ? ' ' : value));
            }
            return sb.toString();
        }

        /**
         * CP/M 8.3 в форме каталога: имя до 8, расширение до 3, пробелы в хвостах полей.
         */
        private static String padCpmName(final String fileName) {
            final String upper = fileName.toUpperCase();
            final int dot = upper.indexOf('.');
            final String base = (dot < 0) ? upper : upper.substring(0, dot);
            final String ext = (dot < 0) ? "" : upper.substring(dot + 1);
            final StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append((i < base.length()) ? base.charAt(i) : ' ');
            }
            for (int i = 0; i < 3; i++) {
                sb.append((i < ext.length()) ? ext.charAt(i) : ' ');
            }
            return sb.toString();
        }

        /**
         * Обратная форма к {@link #padCpmName}: «ИМЯ   EXT» -> «ИМЯ.EXT».
         */
        private static String unpadCpmName(final String padded) {
            final String base = padded.substring(0, 8).trim();
            final String ext = padded.substring(8).trim();
            return base + (ext.isEmpty() ? "" : "." + ext);
        }
    }
}
