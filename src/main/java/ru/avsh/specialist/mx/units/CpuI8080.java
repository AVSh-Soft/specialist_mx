package ru.avsh.specialist.mx.units;

import org.jetbrains.annotations.NotNull;
import ru.avsh.specialist.mx.gui.swing.debugger.types.DebugRegPair;
import ru.avsh.specialist.mx.root.SpecialistMX;
import ru.avsh.specialist.mx.units.memory.MemoryManager;
import ru.avsh.specialist.mx.units.types.CpuDebugCore;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Класс "Процессор Intel 8080A (КР580ВМ80А)".
 *
 * @author -=AVSh=-
 */
public final class CpuI8080 extends CpuDebugCore {
    // Количество тактов для каждой команды CPU
    private static final int[] CYCLES = {
                 4, 10,      7,  5,      5,  5,  7,  4,      4, 10,      7,  5,      5,  5,  7,  4,
                 4, 10,      7,  5,      5,  5,  7,  4,      4, 10,      7,  5,      5,  5,  7,  4,
                 4, 10,     16,  5,      5,  5,  7,  4,      4, 10,     16,  5,      5,  5,  7,  4,
                 4, 10,     13,  5,     10, 10, 10,  4,      4, 10,     13,  5,      5,  5,  7,  4,
                 5,  5,      5,  5,      5,  5,  7,  5,      5,  5,      5,  5,      5,  5,  7,  5,
                 5,  5,      5,  5,      5,  5,  7,  5,      5,  5,      5,  5,      5,  5,  7,  5,
                 5,  5,      5,  5,      5,  5,  7,  5,      5,  5,      5,  5,      5,  5,  7,  5,
                 7,  7,      7,  7,      7,  7,  7,  7,      5,  5,      5,  5,      5,  5,  7,  5,
                 4,  4,      4,  4,      4,  4,  7,  4,      4,  4,      4,  4,      4,  4,  7,  4,
                 4,  4,      4,  4,      4,  4,  7,  4,      4,  4,      4,  4,      4,  4,  7,  4,
                 4,  4,      4,  4,      4,  4,  7,  4,      4,  4,      4,  4,      4,  4,  7,  4,
                 4,  4,      4,  4,      4,  4,  7,  4,      4,  4,      4,  4,      4,  4,  7,  4,
            0x0B05, 10, 0x0A0A, 10, 0x110B, 11,  7, 11, 0x0B05, 10, 0x0A0A, 10, 0x110B, 17,  7, 11,
            0x0B05, 10, 0x0A0A, 10, 0x110B, 11,  7, 11, 0x0B05, 10, 0x0A0A, 10, 0x110B, 17,  7, 11,
            0x0B05, 10, 0x0A0A, 18, 0x110B, 11,  7, 11, 0x0B05,  5, 0x0A0A,  4, 0x110B, 17,  7, 11,
            0x0B05, 10, 0x0A0A,  4, 0x110B, 11,  7, 11, 0x0B05,  5, 0x0A0A,  4, 0x110B, 17,  7, 11
    };

    // Индексы регистров CPU в массиве fRegs (здесь без enum - для скорости)
    private static final int B  = 0;
    private static final int C  = 1;
    private static final int D  = 2;
    private static final int E  = 3;
    private static final int H  = 4;
    private static final int L  = 5;
    private static final int F  = 6;
    private static final int A  = 7;
    private static final int SP = 8;
    private static final int PC = 9;
    // Ячейка памяти M(HL)
    private static final int M  = 6;

    // Индексы регистровых пар для методов getValRegPair()/setValRegPair() (здесь без enum - для скорости)
    private static final int P_BC  = 0;
    private static final int P_DE  = 2;
    private static final int P_HL  = 4;
    private static final int P_PSW = 6;

    // Фазы установки состояния "HOLD" CPU (здесь без enum - для скорости)
    private static final int HOLD_IS_NOT_SET  = 0;
    private static final int HOLD_IN_PROCESS  = 1;
    private static final int HOLD_ACKNOWLEDGE = 2;

    private final int[] fRegs;
    private final AtomicInteger fCycles    ;
    private final AtomicInteger fHoldPhase ;
    private final AtomicBoolean fActive    ;

    private final MemoryManager fMemManager;
    private final MemoryManager  fIoManager;

    private int     fOpCode    ;
    private boolean fTestResult;

    /**
     * Конструктор.
     *
     * @param spMX ссылка на объект класса SpecialistMX - "Компьютер 'Специалист MX'"
     * @param memManager  ссылка на объект класса MemoryManager - "Быстрый диспетчер запоминающих устройств" (запоминающие устройства)
     * @param ioManager ссылка на объект класса MemoryManager - "Быстрый диспетчер запоминающих устройств" (устройства ввода/вывода)
     */
    public CpuI8080(final SpecialistMX spMX, final @NotNull MemoryManager memManager, final MemoryManager ioManager) {
        super(spMX);

        fMemManager = memManager;
         fIoManager =  ioManager;
                                // 0, 1, 2, 3, 4, 5, 6, 7,  8,  9
        fRegs    = new int[10]; // B, C, D, E, H, L, F, A, SP, PC
        fRegs[F] = 0b0000_0010; // Флаги по умолчанию SZ0A_0P1C

           fCycles = new AtomicInteger();
        fHoldPhase = new AtomicInteger();
           fActive = new AtomicBoolean();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String getName() {
        return "Intel 8080A";
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isActive() {
        return fActive.get();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setActive(final boolean active) {
        fActive.set(active);
    }

    /**
     * {@inheritDoc}
     */
    public synchronized void run(final int address) {
        setPC(address);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized void reset(boolean clear) {
        if (clear) {
            Arrays.fill(fRegs, 0);
            fRegs[F] = 0b0000_0010; // по умолчанию SZ0A_0P1C
        } else {
            setPC(0);
        }
    }

    /**
     * {@inheritDoc}
     */
    public synchronized void reset(final int address, final boolean resetMemoryUnits) {
        reset(true);
        setPC(address);
        if (resetMemoryUnits) {
            fMemManager.reset(false);
            if (fIoManager != null) {
                fIoManager.reset(false);
            }
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void pause(boolean mode) {
        hold(mode);
    }

    /**
     * {@inheritDoc}
     */
    public void pauseMemoryUnits(final boolean mode) {
        fMemManager.pause(mode);
        if (fIoManager != null) {
            fIoManager.pause(mode);
        }
    }

    /**
     * {@inheritDoc}
     */
    public void hold(boolean mode) {
        if ((fSpMX != null) && ((fHoldPhase.get() == HOLD_IS_NOT_SET) == mode)) {
            if (mode) {
                if (ClockSpeedGenerator.THREAD_NAME.equals(Thread.currentThread().getName())) {
                    // Для потока тактового генератора останавливаем CPU сразу конечным значением HOLD_ACKNOWLEDGE,
                    // т.к. здесь вызов всегда происходит в последней фазе работы цикла CPU (из метода cmdFinish())
                    fHoldPhase.getAndSet(HOLD_ACKNOWLEDGE);
                } else {
                    // Для других потоков устанавливаем промежуточную фазу остановки CPU и ожидаем её завершения
                    fHoldPhase.getAndSet(HOLD_IN_PROCESS);
                    // noinspection StatementWithEmptyBody
                    while (!fSpMX.isPaused() && (fHoldPhase.get() == HOLD_IN_PROCESS)) {
                        //
                    }
                }
            } else {
                // Запускаем CPU
                fHoldPhase.getAndSet(HOLD_IS_NOT_SET);
            }
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isHoldAcknowledge() {
        return fHoldPhase.get() == HOLD_ACKNOWLEDGE;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized int getCommonRegPair(final int commonPair) {
        return switch (commonPair) {
            case P_BC  -> getRegPair(P_BC );
            case P_DE  -> getRegPair(P_DE );
            case P_HL  -> getRegPair(P_HL );
            case P_PSW -> getRegPair(P_PSW);
            case SP    -> getSP();
            case PC    -> getPC();
            default    -> 0;
        };
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized void setCommonRegPair(final int commonPair, final int value) {
        switch (commonPair) {
            case P_BC  -> setRegPair(P_BC , value);
            case P_DE  -> setRegPair(P_DE , value);
            case P_HL  -> setRegPair(P_HL , value);
            case P_PSW -> setRegPair(P_PSW, value);
            case SP    -> setSP(value);
            case PC    -> setPC(value);
            default    -> {
                //
            }
        }
    }

    // -= Цикл CPU =-

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean cycle() {
        if (!fActive.get()) {
            return true;
        }
        if (fCycles.get() <= 1)  {
            return switch (fHoldPhase.get()) {
                case HOLD_IS_NOT_SET -> {
                    fCycles.set(cmdStart());
                    yield false;
                }
                case HOLD_IN_PROCESS -> {
                    fHoldPhase.getAndSet(HOLD_ACKNOWLEDGE);
                    yield true;
                }
                case HOLD_ACKNOWLEDGE -> true;
                default -> {
                    // Если была установлена некорректная фаза
                    fHoldPhase.getAndSet(HOLD_IS_NOT_SET);
                    fCycles.set(cmdStart());
                    yield false;
                }
            };
        } else {
            if (fCycles.decrementAndGet() == 1) {
                cmdFinish();
                return true;
            }
        }
        return false;
    }

    // -= Методы для отладчика =-

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean debugIsZ80() {
        return false;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized int debugGetValRegPair(final DebugRegPair regPair) {
        return switch (regPair) {
            case AF -> (fRegs[A ] << 8) | fRegs[F];
            case BC -> (fRegs[B ] << 8) | fRegs[C];
            case DE -> (fRegs[D ] << 8) | fRegs[E];
            case HL -> (fRegs[H ] << 8) | fRegs[L];
            case SP ->  fRegs[SP];
            case PC ->  fRegs[PC];
            default -> -1;
        };
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized void debugSetValRegPair(final DebugRegPair regPair, final int value) {
        switch (regPair) {
            case AF -> {
                fRegs[A] = (value >> 8) & 0xFF;
                fRegs[F] =  value & 0b1101_0111 | 0b10;
            }
            case BC -> {
                fRegs[B] = (value >> 8) & 0xFF;
                fRegs[C] =  value & 0xFF;
            }
            case DE -> {
                fRegs[D] = (value >> 8) & 0xFF;
                fRegs[E] =  value & 0xFF;
            }
            case HL -> {
                fRegs[H] = (value >> 8) & 0xFF;
                fRegs[L] =  value & 0xFF;
            }
            case SP -> fRegs[SP] = value & 0xFFFF;
            case PC -> fRegs[PC] = value & 0xFFFF;
            default -> {
                //
            }
        }
    }

    @Override
    public synchronized String toString() {
        return String.format("Значения регистров: SZ0A0P1C=%08d, A=%02X, B=%02X, C=%02X, D=%02X, E=%02X, H=%02X, L=%02X, SP=%04X, PC=%04X%n" +
                             "Память с адреса PC: %02X, %02X, %02X, %02X, %02X, ...",
                Integer.parseInt(Integer.toBinaryString(fRegs[F])),
                fRegs[A], fRegs[B], fRegs[C], fRegs[D], fRegs[E], fRegs[H], fRegs[L], fRegs[SP], fRegs[PC],
                fMemManager.readByte((fRegs[PC]    ) & 0xFFFF),
                fMemManager.readByte((fRegs[PC] + 1) & 0xFFFF),
                fMemManager.readByte((fRegs[PC] + 2) & 0xFFFF),
                fMemManager.readByte((fRegs[PC] + 3) & 0xFFFF),
                fMemManager.readByte((fRegs[PC] + 4) & 0xFFFF));
    }

    // -= Доступ к регистрам =-

    /**
     * Получает значение регистра CPU по коду регистра.
     *
     * @param codeReg B = 0, C = 1, D = 2, E = 3, H = 4, L = 5, M = 6, A = 7
     * @return значение регистра
     */
    private int getReg(int codeReg) {
        return codeReg == M ? fMemManager.readByte(getRegPair(P_HL)) : fRegs[codeReg];
    }

    /**
     * Устанавливает значение регистра CPU по коду регистра.
     *
     * @param codeReg B = 0, C = 1, D = 2, E = 3, H = 4, L = 5, M = 6, A = 7
     * @param value   значение регистра
     */
    private void setReg(int codeReg, int value) {
        if (codeReg == M) {
            fMemManager.writeByte(getRegPair(P_HL), value);
        } else {
            fRegs[codeReg] = value & 0xFF;
        }
    }

    /**
     * Получает значение регистровой пары CPU по коду пары, умноженной на 2.
     *
     * @param codePair BC = 0, DE = 2, HL = 4, PSW = 6
     * @return значение
     */
    private int getRegPair(int codePair) {
        return (codePair == P_PSW) ? (fRegs[codePair] | (fRegs[codePair + 1] << 8)) : (fRegs[codePair + 1] | (fRegs[codePair] << 8));
    }

    /**
     * Устанавливает значение регистровой пары CPU по коду пары, умноженной на 2.
     *
     * @param codePair BC = 0, DE = 2, HL = 4, PSW = 6
     * @param value    значение
     */
    private void setRegPair(int codePair, int value) {
        if (codePair == P_PSW) {
            fRegs[codePair    ] =  value       & 0b1101_0111 | 0b0000_0010; // SZ0A0P1C;
            fRegs[codePair + 1] = (value >> 8) & 0xFF;
        } else {
            fRegs[codePair    ] = (value >> 8) & 0xFF;
            fRegs[codePair + 1] =  value       & 0xFF;
        }
    }

    /**
     * Получает значение флага C (Перенос).
     *
     * @return значение
     */
    private boolean getFlagC() {
        return (fRegs[F] & 1) != 0;
    }

    /**
     * Устанавливает значение флага C (Перенос).
     *
     * @param value значение
     */
    private void setFlagC(boolean value) {
        fRegs[F] = value ? fRegs[F] | 1 : fRegs[F] & 0b1111_1110;
    }

    /**
     * Получает значение флага AC (Дополнительный перенос).
     *
     * @return значение
     */
    private boolean getFlagAC() {
        return (fRegs[F] & 0b1_0000) != 0;
    }

    /**
     * Устанавливает значение флага AC (Дополнительный перенос).
     *
     * @param value значение
     */
    private void setFlagAC(boolean value) {
        fRegs[F] = value ? fRegs[F] | 0b1_0000 : fRegs[F] & 0b1110_1111;
    }

    /**
     * Устанавливает флаги S (Знак), Z (Нуль) и P (Четность).
     *
     * @param r результат вычислений в формате Byte
     */
    private void setFlagsSZP(int r) {
        fRegs[F] = (r & 0x80) == 0 ? fRegs[F] & 0b0111_1111 : fRegs[F] | 0b1000_0000; // S
        fRegs[F] =  r         == 0 ? fRegs[F] | 0b0100_0000 : fRegs[F] & 0b1011_1111; // Z
        fRegs[F] = (((       r & 1) ^
                     ((r >> 1) & 1) ^
                     ((r >> 2) & 1) ^
                     ((r >> 3) & 1) ^
                     ((r >> 4) & 1) ^
                     ((r >> 5) & 1) ^
                     ((r >> 6) & 1) ^
                     ((r >> 7) & 1)) == 0) ? fRegs[F] | 0b100 : fRegs[F] & 0b1111_1011; // P
    }

    /**
     * Складывает два/три байта с установкой всех флагов.
     *
     * @param a первый байт
     * @param b второй байт
     * @param c третий байт
     * @return результат
     */
    private int addByte(int a, int b, int c) {
        int r = a + b + c;
        setFlagC(r > 0xFF);
        setFlagAC((a & 0xF) + (b & 0xF) + (c & 0xF) > 0xF);
        r &= 0xFF;
        setFlagsSZP(r);
        return r;
    }

    /**
     * Вычитает из первого байта второй и третий байт с установкой всех флагов.
     *
     * @param a первый байт
     * @param b второй байт
     * @param c третий байт
     * @return результат
     */
    private int subByte(int a, int b, int c) {
        int r = (a - b - c) & 0xFF;
        setFlagC(a < b + c);
        setFlagAC((a & 0xF) >= (b & 0xF) + (c & 0xF)); // Тут флаг взводится наоборот
        setFlagsSZP(r);
        return r;
    }

    /**
     * Выполняет логическое умножение первого байта на второй с установкой всех флагов.
     *
     * @param a первый байт
     * @param b второй байт
     * @return результат
     */
    private int anaByte(int a, int b) {
        int r = a & b;
        setFlagC(false);
        setFlagAC(((a | b) & 0b1000) != 0);
        setFlagsSZP(r);
        return r;
    }

    /**
     * Реализует команду DAA CPU.
     */
    private void cmdDAA() {
        int s = 0;
        int a = getReg(A);
        boolean fc = getFlagC();

        if (getFlagAC() || (a & 0xF) > 9) {
            s = 6;
        }
        if (fc || (a >> 4) > 9 || ((a >> 4) >= 9 && (a & 0xF) > 9)) {
            s |= 0x60;
            fc = true;
        }
        setReg(A, addByte(a, s, 0));
        setFlagC(fc);
    }

    /**
     * Проверяет флаги по коду условия.
     *
     * @param codeCondition код условия от 0 до 7
     * @return результат проверки
     */
    private boolean testFlags(int codeCondition) {
        int f = fRegs[F];

        return switch (codeCondition) {
                            //SZ0A_0P1C
            case 0  -> (f & 0b0100_0000) == 0; // NZ
            case 1  -> (f & 0b0100_0000) != 0; // Z
            case 2  -> (f & 0b0000_0001) == 0; // NC
            case 3  -> (f & 0b0000_0001) != 0; // C
            case 4  -> (f & 0b0000_0100) == 0; // PO
            case 5  -> (f & 0b0000_0100) != 0; // PE
            case 6  -> (f & 0b1000_0000) == 0; // P
            case 7  -> (f & 0b1000_0000) != 0; // M
            default -> false;
        };
    }

    /**
     * Получает значение регистра SP (Указатель стека).
     *
     * @return значение
     */
    private int getSP() {
        return fRegs[SP];
    }

    /**
     * Устанавливает значение регистра SP (Указатель стека).
     *
     * @param value значение
     */
    private void setSP(int value) {
        fRegs[SP] = value & 0xFFFF;
    }

    /**
     * Получает значение регистра PC (Регистр адреса).
     *
     * @return значение
     */
    private int getPC() {
        return fRegs[PC];
    }

    /**
     * Устанавливает значение регистра PC (Регистр адреса).
     *
     * @param value значение
     */
    private void setPC(int value) {
        fRegs[PC] = value & 0xFFFF;
    }

    /**
     * Помещает значение в стек.
     *
     * @param value значение
     */
    private void pushWord(int value) {
        fRegs[SP] = (fRegs[SP] - 2) & 0xFFFF;
        fMemManager.writeWord(fRegs[SP], value);
    }

    /**
     * Извлекает значение из стека.
     *
     * @return значение
     */
    private int popWord() {
        int v = fMemManager.readWord(fRegs[SP]);
        fRegs[SP] = (fRegs[SP] + 2) & 0xFFFF;
        return v;
    }

    /**
     * Читает байт из памяти по адресу, заданному в регистре PC (Регистр адреса)
     * и увеличивает значение регистра PC на 1.
     *
     * @return считанный из памяти байт
     */
    private int nextBytePC() {
        int v = fMemManager.readByte(fRegs[PC]);
        fRegs[PC] = (fRegs[PC] + 1) & 0xFFFF;
        return v;
    }

    /**
     * Читает слово из памяти по адресу, заданному в регистре PC (Регистр
     * адреса) и увеличивает значение регистра PC на 2.
     *
     * @return считанное из памяти слово
     */
    private int nextWordPC() {
        int v = fMemManager.readWord(fRegs[PC]);
        fRegs[PC] = (fRegs[PC] + 2) & 0xFFFF;
        return v;
    }

    // -= Исполнение команд =-

    /**
     * Начинает выполнение команды CPU.
     *
     * @return количество циклов команды
     */
    private int cmdStart() {
        fOpCode = nextBytePC();
        int cycles = CYCLES[fOpCode];
        if (cycles < 256) {
            return cycles;
        }
        fTestResult = testFlags((fOpCode >> 3) & 0b111);
        return fTestResult ? cycles >> 8 : cycles & 0xFF;
    }

    /**
     * Завершает выполнение команды CPU.
     */
    private void cmdFinish() {
        int r;
        int v;
        boolean f;

        switch (fOpCode) {
            // NOP, 0x00, 00rrr000
            // Undocumented NOP.
            case 0x00, 0x08, 0x10, 0x18, 0x20, 0x28, 0x30, 0x38 -> {
                //
            }

            // LXI, 0x01, 00rr0001
            // rr - 00 (BC), 01 (DE), 10 (HL), 11 (SP)
            case 0x01, 0x11, 0x21, 0x31 -> {
                r = fOpCode >> 3;
                if (r == 6) // SP
                {
                    setSP(nextWordPC());
                } else {
                    setRegPair(r, nextWordPC());
                }
            }

            // STAX, 0x02, 00rr0010
            // rr - 00 (BC), 01 (DE)
            case 0x02, 0x12 -> fMemManager.writeByte(getRegPair(fOpCode >> 3), getReg(A));

            // INX, 0x03, 00rr0011
            // rr - 00 (BC), 01 (DE), 10 (HL), 11 (SP)
            case 0x03, 0x13, 0x23, 0x33 -> {
                r = fOpCode >> 3;
                if (r == 6) // SP
                {
                    setSP(getSP() + 1);
                } else {
                    setRegPair(r, getRegPair(r) + 1);
                }
            }

            // INR, 0x04, 00rrr100
            // rrr - B, C, D, E, H, L, M, A
            case 0x04, 0x0C, 0x14, 0x1C, 0x24, 0x2C, 0x34, 0x3C -> {
                r = fOpCode >> 3;
                v = (getReg(r) + 1) & 0xFF;
                setReg(r, v);
                setFlagAC((v & 0xF) == 0);
                setFlagsSZP(v);
            }

            // DCR, 0x05, 00rrr101
            // rrr - B, C, D, E, H, L, M, A
            case 0x05, 0x0D, 0x15, 0x1D, 0x25, 0x2D, 0x35, 0x3D -> {
                r = fOpCode >> 3;
                v = (getReg(r) - 1) & 0xFF;
                setReg(r, v);
                setFlagAC((v & 0xF) != 0xF); // Тут флаг взводится наоборот
                setFlagsSZP(v);
            }

            // MVI, 0x06, 00rrr110
            // rrr - B, C, D, E, H, L, M, A
            case 0x06, 0x0E, 0x16, 0x1E, 0x26, 0x2E, 0x36, 0x3E -> setReg(fOpCode >> 3, nextBytePC());
            case 0x07 -> {
                v = getReg(A);
                f = (v & 0x80) != 0;
                v = (v << 1) & 0xFF;
                setFlagC(f);
                if (f) {
                    setReg(A, v | 1);
                } else {
                    setReg(A, v);
                }
            }

            // DAD, 0x09, 00rr1001
            // rr - 00 (BC), 01 (DE), 10 (HL), 11 (SP)
            case 0x09, 0x19, 0x29, 0x39 -> {
                r = (fOpCode & 0b0011_0000) >> 3;
                v = getRegPair(P_HL) + (r == 6 ? getSP() : getRegPair(r));
                setFlagC((v & 0x1_0000) != 0);
                setRegPair(P_HL, v);
            }

            // LDAX, 0x0A, 00rr1010
            // rr - 00 (BC), 01 (DE)
            case 0x0A, 0x1A -> setReg(A, fMemManager.readByte(getRegPair((fOpCode & 0b0011_0000) >> 3)));

            // DCX, 0x0B, 00rr1011
            // rr - 00 (BC), 01 (DE), 10 (HL), 11 (SP)
            case 0x0B, 0x1B, 0x2B, 0x3B -> {
                r = (fOpCode & 0b0011_0000) >> 3;
                if (r == 6) // SP
                {
                    setSP(getSP() - 1);
                } else {
                    setRegPair(r, getRegPair(r) - 1);
                }
            }

            // RRC
            case 0x0F -> {
                v = getReg(A);
                f = (v &  1) != 0;
                v = (v >> 1) & 0xFF;
                setFlagC(f);
                if (f) {
                    setReg(A, v | 0x80);
                } else {
                    setReg(A, v);
                }
            }

            // RAL
            case 0x17 -> {
                v = getReg(A);
                f = getFlagC();
                setFlagC((v & 0x80) != 0);
                v = (v << 1) & 0xFF;
                if (f) {
                    setReg(A, v | 1);
                } else {
                    setReg(A, v);
                }
            }

            // RAR
            case 0x1F -> {
                v = getReg(A);
                f = getFlagC();
                setFlagC((v & 1) != 0);
                v = (v >> 1) & 0xFF;
                if (f) {
                    setReg(A, v | 0x80);
                } else {
                    setReg(A, v);
                }
            }

            // SHLD addr
            case 0x22 -> fMemManager.writeWord(nextWordPC(), getRegPair(P_HL));

            // DAA
            case 0x27 -> cmdDAA();

            // LHLD addr
            case 0x2A -> setRegPair(P_HL, fMemManager.readWord(nextWordPC()));

            // CMA
            case 0x2F -> setReg(A, getReg(A) ^ 0xFF);

            // STA addr
            case 0x32 -> fMemManager.writeByte(nextWordPC(), getReg(A));

            // STC
            case 0x37 -> setFlagC(true);

            // LDA addr
            case 0x3A -> setReg(A, fMemManager.readByte(nextWordPC()));

            // CMC
            case 0x3F -> setFlagC(!getFlagC());

            // MOV, 0x40, 01dddsss
            // ddd, sss - B, C, D, E, H, L, M, A
            case 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4A, 0x4B, 0x4C, 0x4D, 0x4E, 0x4F, 0x50,
                 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x5B, 0x5C, 0x5D, 0x5E, 0x5F, 0x60, 0x61,
                 0x62, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x6F, 0x70, 0x71, 0x72,
                 0x73, 0x74, 0x75, 0x77, 0x78, 0x79, 0x7A, 0x7B, 0x7C, 0x7D, 0x7E, 0x7F ->
                    setReg((fOpCode >> 3) & 0b111, getReg(fOpCode & 0b111));

            // HLT - halt запускает отладчик
            case 0x76 -> {
                setPC(getPC() - 1);
                startDebugger();
            }

            // ADD, 0x80, 10000rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87 ->
                    setReg(A, addByte(getReg(A), getReg(fOpCode & 0b111), 0));

            // ADC, 0x80, 10001rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0x88, 0x89, 0x8A, 0x8B, 0x8C, 0x8D, 0x8E, 0x8F ->
                    setReg(A, addByte(getReg(A), getReg(fOpCode & 0b111), getFlagC() ? 1 : 0));


            // SUB, 0x90, 10010rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0x90, 0x91, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97 ->
                    setReg(A, subByte(getReg(A), getReg(fOpCode & 0b111), 0));

            // SBB, 0x98, 10010rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0x98, 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F ->
                    setReg(A, subByte(getReg(A), getReg(fOpCode & 0b111), getFlagC() ? 1 : 0));

            // ANA, 0xA0, 10100rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0xA0, 0xA1, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7 ->
                    setReg(A, anaByte(getReg(A), getReg(fOpCode & 0b111)));

            // XRA, 0xA0, 10101rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0xA8, 0xA9, 0xAA, 0xAB, 0xAC, 0xAD, 0xAE, 0xAF -> {
                v = getReg(A) ^ getReg(fOpCode & 0b111);
                setReg(A, v);
                setFlagsSZP(v);
                setFlagC (false);
                setFlagAC(false);
            }

            // ORA, 0xB0, 10110rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0xB0, 0xB1, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7 -> {
                v = getReg(A) | getReg(fOpCode & 0b111);
                setReg(A, v);
                setFlagsSZP(v);
                setFlagC (false);
                setFlagAC(false);
            }

            // CMP, 0xB0, 10111rrr
            // rrr - B, C, D, E, H, L, M, A
            case 0xB8, 0xB9, 0xBA, 0xBB, 0xBC, 0xBD, 0xBE, 0xBF -> subByte(getReg(A), getReg(fOpCode & 0b111), 0);

            // RNZ, RZ, RNC, RC, RPO, RPE, R, RM, 0xC0, 11ccc000
            // ccc - NZ, Z, NC, C, PO, PE, P, M
            case 0xC0, 0xC8, 0xD0, 0xD8, 0xE0, 0xE8, 0xF0, 0xF8 -> {
                if (fTestResult) {
                    setPC(popWord());
                }
            }

            // POP, 0xC1, 11rr0001
            // rr - 00 (BC), 01 (DE), 10 (HL), 11 (PSW)
            case 0xC1, 0xD1, 0xE1, 0xF1 -> {
                r = (fOpCode & 0b0011_0000) >> 3;
                if (r == P_PSW) //                        PSW = SZ0A_0P1C
                {
                    setRegPair(r, popWord() & 0b1111_1111_1101_0111 | 0b10);
                } else {
                    setRegPair(r, popWord());
                }
            }

            // JNZ, JZ, JNC, JC, JPO, JPE, JP, JM, 0xC2, 11ccc010
            // ccc - NZ, Z, NC, C, PO, PE, P, M
            case 0xC2, 0xCA, 0xD2, 0xDA, 0xE2, 0xEA, 0xF2, 0xFA -> {
                v = nextWordPC();
                if (fTestResult) {
                    setPC(v);
                }
            }

            // JMP, 0xc3, 1100r011
            // JMP addr
            // JMP addr, undocumented
            case 0xC3, 0xCB -> setPC(nextWordPC());

            // CNZ, CZ, CNC, CC, CPO, CPE, CP, CM, 0xC4, 11ccc100
            // ccc - NZ, Z, NC, C, PO, PE, P, M
            case 0xC4, 0xCC, 0xD4, 0xDC, 0xE4, 0xEC, 0xF4, 0xFC -> {
                v = nextWordPC();
                if (fTestResult) {
                    pushWord(getPC());
                    setPC(v);
                }
            }

            // PUSH, 0xC5, 11rr0101
            // rr - 00 (BC), 01 (DE), 10 (HL), 11 (PSW)
            case 0xC5, 0xD5, 0xE5, 0xF5 -> pushWord(getRegPair((fOpCode & 0b0011_0000) >> 3));

            // ADI data8
            case 0xC6 -> setReg(A, addByte(getReg(A), nextBytePC(), 0));

            // RST, 0xC7, 11aaa111
            // aaa - 000(0)-111(7), address = aaa*8 (0 to 0x38).
            case 0xC7, 0xCF, 0xD7, 0xDF, 0xE7, 0xEF, 0xF7, 0xFF -> {
                pushWord(getPC());
                setPC(fOpCode & 0b0011_1000);
            }

            // RET, 0xC9, 110r1001
            // RET
            // RET, undocumented
            case 0xC9, 0xD9 -> setPC(popWord());

            // CALL, 0xCD, 11rr1101
            // CALL addr
            // CALL, undocumented
            case 0xCD, 0xDD, 0xED, 0xFD -> {
                v = nextWordPC();
                pushWord(getPC());
                setPC(v);
            }

            // ACI data8
            case 0xCE -> setReg(A, addByte(getReg(A), nextBytePC(), getFlagC() ? 1 : 0));

            // OUT port8
            case 0xD3 -> {
                v = nextBytePC();
                // I8080 выставляет порт и на младший, и на старший байт шины адреса
                ((fIoManager == null) ? fMemManager : fIoManager).writeByte(v | (v << 8), getReg(A));
            }

            // SUI data8
            case 0xD6 -> setReg(A, subByte(getReg(A), nextBytePC(), 0));

            // IN port8
            case 0xDB -> {
                v = nextBytePC();
                // I8080 выставляет порт и на младший, и на старший байт шины адреса
                setReg(A, ((fIoManager == null) ? fMemManager : fIoManager).readByte(v | (v << 8)));
            }

            // SBI data8
            case 0xDE -> setReg(A, subByte(getReg(A), nextBytePC(), getFlagC() ? 1 : 0));

            // XTHL
            case 0xE3 -> {
                v = fMemManager.readWord(getSP());
                fMemManager.writeWord(getSP(), getRegPair(P_HL));
                setRegPair(P_HL, v);
            }

            // ANI data8
            case 0xE6 -> setReg(A, anaByte(getReg(A), nextBytePC()));

            // PCHL
            case 0xE9 -> setPC(getRegPair(P_HL));

            // XCHG
            case 0xEB -> {
                r = getRegPair(P_DE);
                setRegPair(P_DE, getRegPair(P_HL));
                setRegPair(P_HL, r);
            }

            // XRI data8
            case 0xEE -> {
                v = getReg(A) ^ nextBytePC();
                setReg(A, v);
                setFlagsSZP(v);
                setFlagC (false);
                setFlagAC(false);
            }

            // DI/EI, 1111c011
            // C - 0 (DI), 1 (EI)
            case 0xF3, 0xFB -> {
                //
            }

            // ORI data8
            case 0xF6 -> {
                v = getReg(A) | nextBytePC();
                setReg(A, v);
                setFlagsSZP(v);
                setFlagC (false);
                setFlagAC(false);
            }

            // SPHL
            case 0xF9 -> setSP(getRegPair(P_HL));

            // CPI data8
            case 0xFE -> subByte(getReg(A), nextBytePC(), 0);

            default -> {
                //
            }
        }
        // Проверяем ловушку для следующей команды CPU
        checkTraps(getPC());
    }
}