package ru.avsh.specialist.mx.units;

import ru.avsh.specialist.mx.units.types.ClockedUnit;
import ru.avsh.specialist.mx.units.types.CpuCore;
import ru.avsh.specialist.mx.units.types.ObserverUnit;
import ru.avsh.specialist.mx.utils.RobustIntervalTracker;

import java.util.Arrays;

/**
 * Класс "Тактовый генератор".
 */
public final class ClockSpeedGenerator implements Runnable {
    // Основные константы тактового генератора
    public  static final String THREAD_NAME      =   "ClockSpeedGenerator"; // Имя потока
    public  static final int    CLOCK_SPEED      =              2_000_000 ; // Тактовая частота в Гц
    public  static final int    CYCLES           =                 66_000 ; // Количество тактов, которое необходимо выполнить
    public  static final long   CYCLES_FOR_NANOS = CYCLES * 1_000_000_000L;

    // Миллисекунда в наносекундах: порог осмысленного сна до дедлайна и делитель в мс
    private static final long MILLIS_OF_NANOS = 1_000_000L;

    // Оба массива читаются и меняются только под монитором this: горячий цикл
    // пульса держит его весь пульс, а все мутаторы объявлены synchronized
    private final Object                fMutex          ;
    private       ClockedUnit[]         fClockedUnits   ;
    private       ObserverUnit[]        fObserverUnits  ;
    private final RobustIntervalTracker fIntervalTracker;

    private volatile CpuCore  fCPU       ;
    private volatile int      fIndexCPU  ;
    private volatile boolean  fWaitFlag  ;
    private volatile boolean  fPauseFlag ;
    private volatile int      fClockSpeed;
    private volatile long     fCyclesTime;
    private volatile long     fCyclesCounter  ;
    private volatile boolean  fPrevCpuHoldMode;

    /**
     * Конструктор.
     */
    public ClockSpeedGenerator(int clockSpeed) {
        fMutex           = new Object();
        fClockedUnits    = new ClockedUnit[0];
        fObserverUnits   = new ObserverUnit[0];
        fIntervalTracker = new RobustIntervalTracker(1000);
        fIndexCPU        =   -1;
        fPauseFlag       = true;
        setClockSpeed(clockSpeed);
    }

    @Override
    public String toString() {
        return String.format("Частота процессора: %.1fМГц", getClockSpeed() / 1_000_000F);
    }

    @Override
    public void run() {
        long startTime = System.nanoTime();
        long deadline  = startTime; // Абсолютный дедлайн очередного пульса (ведется накопительно)
        long remainingTime;

        // Присваиваем имя потоку
        Thread.currentThread().setName(THREAD_NAME);

        try {
            // Основной цикл работы тактового генератора
            for (; ; ) {
                // Если установлена пауза -
                if (fPauseFlag) {
                    // завершаем команду CPU
                    execOneCmdCPU();
                    // переводим поток генератора в состояние ожидания
                    synchronized (fMutex) {
                        // Здесь выполняем присвоение fWaitFlag = fPauseFlag с одновременной проверкой
                        while (fWaitFlag = fPauseFlag) {
                            fMutex.wait();
                        }
                    }
                    // После паузы время отсчитывается заново: простой не отыгрывается
                    startTime = System.nanoTime();
                    deadline  = startTime + fCyclesTime;
                }

                // Выполняем заданное количество тактов генератора без задержек
                synchronized (this) {
                    final long end = fCyclesCounter + CYCLES;
                    // Ссылка на массив читается раз на пульс: enhanced-for по
                    // массиву итератора не создаёт, а состав массива на время
                    // пульса неизменен — мутаторы синхронизированы на том же
                    // мониторе
                    final ClockedUnit[] units = fClockedUnits;
                    for (; !fPauseFlag && (fCyclesCounter < end); fCyclesCounter++) {
                        // Выполняем один такт у тактируемых устройств
                        for (final ClockedUnit fClockedUnit : units) {
                            fClockedUnit.cycle();
                        }
                    }
                }

                if (!fPauseFlag) {
                    // Если было прерывание потока - выходим из цикла
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    // Усыпляем поток на оставшееся до дедлайна время
                    final long currentTime = System.nanoTime();
                    if ((remainingTime = deadline - currentTime) >= MILLIS_OF_NANOS) {
                        fIntervalTracker.recordInterval(currentTime - startTime);
                        Thread.sleep(remainingTime / MILLIS_OF_NANOS);
                    }
                    // Делаем точную подгонку под дедлайн выполнения заданного количества тактов
                    // noinspection StatementWithEmptyBody
                    while (deadline > (startTime = System.nanoTime())) {
                        //
                    }
                    // Дедлайн накопительный: опоздание пульса не сдвигает следующий -
                    // средний темп равен номиналу, Speaker не накапливает задержку звука
                    final long  nextDeadline  = deadline   + fCyclesTime;
                    // Потерю темпа не отыгрываем спринтом: дедлайн переносится
                    deadline = (nextDeadline <= startTime) ? (startTime + fCyclesTime) : nextDeadline;
                }
            }
        } catch (InterruptedException _) {
            // Restore the interrupted status
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Добавляет тактируемое устройство.
     *
     * @param clockedUnit тактируемое устройство
     */
    public synchronized void addClockedUnit(final ClockedUnit clockedUnit) {
        if ((clockedUnit != null) && (indexOf(fClockedUnits, clockedUnit) < 0)) {
            if ((clockedUnit instanceof CpuCore cpuCore) && (fCPU == null)) {
                // Первый зарегистрированный процессор считается активным до вызова setActiveCpu()
                fCPU      = cpuCore;
                fIndexCPU = fClockedUnits.length;
            }
            fClockedUnits = Arrays.copyOf(fClockedUnits, fClockedUnits.length + 1);
            fClockedUnits[fClockedUnits.length - 1] = clockedUnit;
        }
    }

    /**
     * Добавляет устройство-наблюдатель.
     *
     * @param observerUnit устройство-наблюдатель
     */
    public synchronized void addObserverUnit(final ObserverUnit observerUnit) {
        if ((observerUnit != null) && (indexOf(fObserverUnits, observerUnit) < 0)) {
            fObserverUnits = Arrays.copyOf(fObserverUnits, fObserverUnits.length + 1);
            fObserverUnits[fObserverUnits.length - 1] = observerUnit;
        }
    }

    /**
     * Возвращает время для выполнения CYCLES тактов.
     *
     * @return время в наносекундах.
     */
    public long getCyclesTime() {
        return fCyclesTime;
    }

    /**
     * Возвращает значение счетчика тактов.
     *
     * @return значение счетчика тактов
     */
    public long getCyclesCounter() {
        return fCyclesCounter;
    }

    /**
     * Задает процессор, который считается активным для режима "Пауза".
     * (Вспомогательный метод для смены процессора в эмуляторе)
     *
     * @param cpu процессор или null
     */
    public synchronized void setActiveCpu(final CpuCore cpu) {
        if (cpu != null) {
            fCPU = cpu;
            final int index = indexOf(fClockedUnits, cpu);
            if (index >= 0) {
                fIndexCPU = index;
            }
        }
    }

    /**
     * Возвращает значение тактовой частоты.
     *
     * @return тактовая частота в Гц
     */
    public int getClockSpeed() {
        return fClockSpeed;
    }

    /**
     * Возвращает приблизительное значение пиковой тактовой частоты
     * (зависит от ПК, на котором работает эмулятор и участка выполняемого кода).
     *
     * @return тактовая частота в Гц
     */
    public int getPeakClockSpeed() {
        final long medianInterval = fIntervalTracker.getMedianInterval();
        return (medianInterval == 0) ? CLOCK_SPEED : (int) (CYCLES_FOR_NANOS / medianInterval);
    }

    /**
     * Задает тактовую частоту.
     *
     * @param clockSpeed тактовая частота в Гц
     */
    public synchronized void setClockSpeed(final int clockSpeed) {
        fClockSpeed = clockSpeed;
        fCyclesTime = Math.round(CYCLES_FOR_NANOS / (double) clockSpeed);
        for (final ObserverUnit observerUnit : fObserverUnits) {
            observerUnit.update();
        }
    }

    /**
     * Показывает приостановлен тактовый генератор или нет.
     *
     * @return - true = тактовый генератор приостановлен
     */
    public boolean isPaused() {
        return fPauseFlag;
    }

    /**
     * Переводит тактовый генератор в режим "Пауза".
     *
     * @param mode true/false = установить/снять режим "Пауза"
     * @param mem  true = устанавливать/снимать режим "Пауза" и для запоминающих устройств
     */
    public void pause(final boolean mode, final boolean mem) {
        if (fPauseFlag != mode) {
            if (mode) {
                // Останавливаем CPU и устройства памяти
                if ((fCPU != null) && mem) {
                    // CPU
                    fPrevCpuHoldMode = fCPU.isHoldAcknowledge();
                    fCPU.hold            (true);
                    // Устройства
                    fCPU.pauseMemoryUnits(true);
                }

                // Останавливаем тактовый генератор
                fPauseFlag = true;
                for (int i = 1000; !fWaitFlag && (i > 0); i--) {
                    try {
                        Thread.sleep(1L); // спим 1мс
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
            } else {
                // Пробуждаем тактовый генератор
                fPauseFlag = false;
                synchronized (fMutex) {
                    fMutex.notifyAll();
                }

                // Пробуждаем CPU и устройства памяти
                if ((fCPU != null) && mem) {
                    // Устройства
                    fCPU.pauseMemoryUnits(false);
                    // CPU
                    if (!fPrevCpuHoldMode) {
                        fCPU.hold(false);
                    }
                }
            }
        }
    }

    /**
     * Выполняет одну команду CPU в режиме "Пауза" тактового генератора.
     * Пошагово исполняется активный процессор; неактивные процессоры тактируются,
     * но команд не исполняют.
     * (Метод для вызова из отладчика)
     *
     * @return true = команда выполнена успешно
     */
    public synchronized boolean execOneCmdCPU() {
        final CpuCore cpu = fCPU;
        if (fPauseFlag && (fIndexCPU >= 0) && !cpu.isHoldAcknowledge()) {
            boolean flag = true;
            do {
                // Адресуемся к массиву через локальную копию индекса: его может сменить setActiveCpu()
                final int activeIndex = fIndexCPU;
                for (int index = 0; index < fClockedUnits.length; index++) {
                    if (index == activeIndex) {
                        flag = fClockedUnits[index].cycle();
                    } else {
                        fClockedUnits[index].cycle();
                    }
                }
            } while (!flag);
            return true;
        }
        return false;
    }

    /**
     * Ищет элемент сравнением ссылок: устройства регистрируются по одному
     * экземпляру, переопределения equals у них нет.
     *
     * @param array массив
     * @param item  искомый элемент
     *
     * @return индекс элемента или -1, если он не найден
     */
    private static int indexOf(final Object[] array, final Object item) {
        for (int index = 0; index < array.length; index++) {
            if (array[index] == item) {
                return index;
            }
        }
        return -1;
    }
}