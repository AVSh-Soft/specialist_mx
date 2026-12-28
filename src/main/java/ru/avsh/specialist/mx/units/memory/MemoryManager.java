package ru.avsh.specialist.mx.units.memory;

import ru.avsh.specialist.mx.units.types.MemoryUnit;

import java.util.Arrays;

/**
 * Класс "Быстрый диспетчер запоминающих устройств".
 * <p>
 * Горячие методы {@link #readByte(int)} и {@link #writeByte(int, int)} работают без блокировок
 * по иммутабельному снимку топологии ({@link Snapshot}): для адресов с одним устройством
 * обращение идёт напрямую без цикла по цепочке покрытия.
 *
 * @author -=AVSh=-
 */
public final class MemoryManager implements MemoryUnit {
    private static final int STORAGE_SIZE =  0x1_0000;
    private static final int ADDRESS_MASK =  0x0_FFFF;
    // Максимальное количество запоминающих устройств
    private static final int   MAX_STORAGE_UNITS = 50;
    private static final int[] EMPTY_CHAIN       = new int[0];

    private final      int[][] fAddresses   = new     int[2][MAX_STORAGE_UNITS];
    private final MemoryUnit[] fMemoryUnits = new MemoryUnit[MAX_STORAGE_UNITS];

    private int fSize;
    private volatile Snapshot fSnapshot = Snapshot.EMPTY;

    private static boolean equalsIndices(final int[] chain, final int[] buffer, final int count) {
        for (int i = 0; i < count; i++) {
            if (chain[i] != buffer[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Добавляет запоминающее устройство (устройства с нулевой длиной памяти и выходящие
     * за границы диапазона адресов 64K не добавляются).
     *
     * @param startAddress начальный адрес размещения устройства
     * @param memoryUnit   запоминающее устройство
     */
    public synchronized void addMemoryUnit(final int startAddress, final MemoryUnit memoryUnit) {
        final int endAddress = (memoryUnit == null) ? -1 : startAddress + memoryUnit.storageSize() - 1;
        if (          (startAddress >= 0)
                &&    (endAddress   >= startAddress)
                &&    (endAddress   <  STORAGE_SIZE)
                && add(startAddress, endAddress, memoryUnit)) {
            fSnapshot = buildSnapshot();
        }
    }

    @Override
    public int storageSize() {
        return STORAGE_SIZE;
    }

    /**
     * Читает байт по заданному адресу из запоминающего устройства.
     * Чтение осуществляется из первого встречного устройства с активным откликом ({@code != -1}).
     *
     * @param address заданный адрес
     * @return считанный байт (0x00..0xFF)
     */
    @Override
    public int readByte(final int address) {
        final int        cleanAddress = address & ADDRESS_MASK;
        final Snapshot   snapshot     = fSnapshot;
        final MemoryUnit single       = snapshot.fastUnit[cleanAddress];
        if (single != null) {
            final int value = single.readByte(cleanAddress - snapshot.fastBase[cleanAddress]);
            return   (value == -1) ? 0xFF : (value & 0xFF);
        }

        final int[] chain = snapshot.chains[cleanAddress];
        if (chain.length == 0) {
            return 0xFF;
        }

        final MemoryUnit[] units  = snapshot.units ;
        final        int[] starts = snapshot.starts;
        for (final int idx : chain) {
            final int value = units[idx].readByte(cleanAddress - starts[idx]);
            if (value != -1) {
                return value & 0xFF;
            }
        }
        return 0xFF;
    }

    /**
     * Читает байт по заданному адресу для отладчика с минимальным влиянием на устройства.
     *
     * @param address заданный адрес
     * @return считанный байт (0x00..0xFF)
     */
    @Override
    public int debugReadByte(final int address) {
        final int        cleanAddress = address & ADDRESS_MASK;
        final Snapshot   snapshot     = fSnapshot;
        final MemoryUnit single       = snapshot.fastUnit[cleanAddress];
        if (single != null) {
            final int value = single.debugReadByte(cleanAddress - snapshot.fastBase[cleanAddress]);
            return   (value == -1) ? 0xFF : (value & 0xFF);
        }

        final MemoryUnit[] units  = snapshot.units ;
        final        int[] starts = snapshot.starts;
        for (final int idx : snapshot.chains[cleanAddress]) {
            final int value = units[idx].debugReadByte(cleanAddress - starts[idx]);
            if (value != -1) {
                return value & 0xFF;
            }
        }
        return 0xFF;
    }

    /**
     * Читает 16-битное слово (little-endian) с закольцовкой на границе 64 КБ.
     *
     * @param address заданный адрес
     * @return считанное слово (0x0000..0xFFFF)
     */
    public int readWord(final int address) {
        return readByte(address) | (readByte((address + 1) & ADDRESS_MASK) << 8);
    }

    /**
     * Записывает байт по заданному адресу во все покрывающие его устройства.
     *
     * @param address заданный адрес
     * @param value   записываемый байт
     */
    @Override
    public void writeByte(final int address, final int value) {
        final int        cleanAddress = address & ADDRESS_MASK;
        final int        data         = value   & 0xFF;
        final Snapshot   snapshot     = fSnapshot;
        final MemoryUnit single       = snapshot.fastUnit[cleanAddress];
        if (single != null) {
            single.writeByte(cleanAddress - snapshot.fastBase[cleanAddress], data);
            return;
        }

        final int[] chain = snapshot.chains[cleanAddress];
        if (chain.length == 0) {
            return;
        }

        final MemoryUnit[] units  = snapshot.units ;
        final        int[] starts = snapshot.starts;
        for (final int idx : chain) {
            units[idx].writeByte(cleanAddress - starts[idx], data);
        }
    }

    /**
     * Записывает 16-битное слово (little-endian) с закольцовкой на границе 64 КБ.
     *
     * @param address заданный адрес
     * @param word    записываемое слово
     */
    public void writeWord(final int address, final int word) {
        writeByte(address, word);
        writeByte((address + 1) & ADDRESS_MASK, word >> 8);
    }

    @Override
    public synchronized void reset(final boolean clear) {
        for (int i = 0; i < fSize; i++) {
            fMemoryUnits[i].reset(clear);
        }
    }

    @Override
    public synchronized void pause(final boolean mode) {
        for (int i = 0; i < fSize; i++) {
            fMemoryUnits[i].pause(mode);
        }
    }

    @Override
    public synchronized void close() {
        for (int i = 0; i < fSize; i++) {
            fMemoryUnits[i].close();
        }
    }

    private boolean add(final int startAddress, final int endAddress, final MemoryUnit memoryUnit) {
        int    index = 0;
        for (; index < fSize; index++) {
            if (fMemoryUnits[index].equals(memoryUnit) && (fAddresses[0][index] == startAddress)) {
                return false;
            }
        }
        if (fSize >= MAX_STORAGE_UNITS) {
            return false;
        }
        for (index = 0; index < fSize; index++) {
            if (fAddresses[0][index] > startAddress) {
                for (int i = fSize; i > index; i--) {
                    fAddresses[0][i] = fAddresses[0][i - 1];
                    fAddresses[1][i] = fAddresses[1][i - 1];
                    fMemoryUnits [i] = fMemoryUnits [i - 1];
                }
                break;
            }
        }
        fAddresses[0][index] = startAddress;
        fAddresses[1][index] = endAddress  ;
        fMemoryUnits [index] = memoryUnit  ;
        fSize++;
        return true;
    }

    private Snapshot buildSnapshot() {
        final MemoryUnit[] units  = Arrays.copyOf(fMemoryUnits , fSize);
        final int[]        starts = Arrays.copyOf(fAddresses[0], fSize);
        final MemoryUnit[] fastU  = new MemoryUnit[STORAGE_SIZE];
        final int[]        fastB  = new int[STORAGE_SIZE]  ;
        final int[][]      chains = new int[STORAGE_SIZE][];

        final int[] buffer = new int[fSize];
        int[] previous = EMPTY_CHAIN;

        for (int address = 0; address < STORAGE_SIZE; address++) {
             int count   = 0;
            for (int i   = 0; (i < fSize) && (starts[i] <= address); i++) {
                if (fAddresses[1][i] >= address) {
                    buffer[count++]  =  i;
                }
            }
            if (count == 0) {
                chains[address] = EMPTY_CHAIN;
            } else if (count == 1) {
                final int idx   = buffer[ 0 ];
                fastU [address] = units [idx];
                fastB [address] = starts[idx];
                chains[address] = EMPTY_CHAIN;
            } else if ((previous.length == count) && equalsIndices(previous, buffer, count)) {
                chains[address] = previous;
            } else {
                final int[] chain = Arrays.copyOf(buffer, count);
                chains[address] = chain;
                previous        = chain;
            }
        }
        return new Snapshot(units, starts, fastU, fastB, chains);
    }

    private record Snapshot(MemoryUnit[] units, int[] starts, MemoryUnit[] fastUnit, int[] fastBase, int[][] chains) {

        static final Snapshot EMPTY = new Snapshot(
                new MemoryUnit[0],
                new        int[0],
                new MemoryUnit[STORAGE_SIZE],
                new        int[STORAGE_SIZE],
                createEmptyChains());

        private static int[][] createEmptyChains() {
            final int[][] arr = new int[STORAGE_SIZE][];
            Arrays.fill(arr, EMPTY_CHAIN);
            return arr;
        }
    }
}
