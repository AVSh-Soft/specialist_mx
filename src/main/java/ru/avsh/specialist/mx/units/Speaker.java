package ru.avsh.specialist.mx.units;

import org.jetbrains.annotations.NotNull;
import ru.avsh.specialist.mx.units.types.ObserverUnit;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.io.Serial;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Класс "Speaker (динамик)".
 *
 * @author -=AVSh=-
 */
public final class Speaker implements ObserverUnit {
    // Константы для разбивки на сэмплы
    private static final float SAMPLE_RATE      = 44100F;
    // Константы для задания времени наполнения буфера
    private static final int   BUF_TIME         =    100; // В миллисекундах
    private static final int   BUF_SAMPLES_TIME = Math.round((SAMPLE_RATE * BUF_TIME) / 1000); // В семплах
    // Прочие константы
    private static final float SAMPLES_PER_MS   = SAMPLE_RATE  / 1000;
    private static final int   SAMPLES_PER_2MS  = Math.round(2 * SAMPLES_PER_MS);
    // Синхронизация звука с машиной: расхождение шкал "машина / реальное время" копится в отставании звука
    private static final float GAIN_NEUTRAL      =  1F;          // Нейтральный коэффициент синхронизации - номинальная разбивка
    private static final long  WINDOW_UNSET      = -1L;          // Признак того, что окно измерения темпа закрыто
    private static final long  DRC_PROBE_NANOS   = 100_000_000L; // Интервал проверки темпа (~100 мс)
    private static final int   DRC_WINDOW_PROBES =  20;          // Окно измерения - проверок (~2 с)
    private static final int   DRC_MIN_PULSES    =   5;          // Окно короче этого числа пульсов генератора пропускается
    private static final float DRC_TRACKING      = 0.1F  ;       // Скорость слежения коэффициента за окно
    private static final float DRC_LEVEL_TRIM    = 0.002F;       // Подтяжка запаса сэмплов к BUF_SAMPLES_TIME
    private static final float DRC_TRIM_LIMIT    =  1F;          // Предел ошибки запаса - дальше подтяжка не растет
    private static final float DRC_GAIN_MIN      = 0.98F;        // Нижняя граница коэффициента (сдвиг высоты тона не более ±2%)
    private static final float DRC_GAIN_MAX      = 1.02F;        // Верхняя граница коэффициента

    private final Object fMutex;
    private final SourceDataLine fSDL;
    private final SoundQueue fSoundQueue;
    private final ClockSpeedGenerator fGen;
    private final SoundProcessor fSoundProcessor;

    private final AtomicLong    fPrevTime;
    private final AtomicBoolean fCurBit  ;
    private final AtomicBoolean fCurBit8255;
    private final AtomicBoolean fCurBit8253;
    private final AtomicReference<SpeakerParameters> fParameters;

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Внутренний класс "Звуковая очередь".
     */
    private static class SoundQueue extends ConcurrentLinkedQueue<Integer> {
        @Serial
        private static final long serialVersionUID = 5717602369118717669L;

        // Счетчик времени всех полупериодов в очереди
        private final AtomicInteger fTime = new AtomicInteger();

        /**
         * Вставляет звуковой полупериод в очередь.
         *
         * @param halfCycle полупериод
         */
        void offerInt(int halfCycle) {
            if (super.offer(halfCycle)) {
                fTime.getAndAdd(halfCycle);
            }
        }

        /**
         * Извлекает звуковой полупериод из очереди.
         *
         * @return полупериод
         */
        int pollInt() {
            final Integer halfCycle = super.poll();
            if (halfCycle != null) {
                fTime.getAndAdd(-halfCycle);
                return halfCycle;
            }
            return 0;
        }

        /**
         * Возвращает время всех полупериодов в очереди.
         *
         * @return время всех полупериодов в очереди
         */
        long getTime() {
            return fTime.get();
        }
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Внутренний класс "Звуковой процессор".
     */
    private class SoundProcessor implements Runnable {
        private final int    fBufSize = fSDL.getBufferSize(); // Размера буфера в SDL хватает на воспроизведение в течении 1/2 сек
        private final byte[] fBuf     =   new byte[fBufSize]; // Выделяем буфер под сэмплы == буферу SDL

        private volatile boolean fRunning = false;
        private volatile boolean fBusy    = false;

        // Множитель номинальной разбивки; живет только в потоке процессора - volatile не требуется
        private float fGain = GAIN_NEUTRAL;
        // Якоря окна измерения темпа; WINDOW_UNSET - окно еще не открыто
        private long fRateCycles;
        private long fRateNanos ;
        private long fRateFrames = WINDOW_UNSET;
        private int  fRateChunks ;
        // Момент следующей периодической проверки темпа
        private long fNextProbeNanos;
        // Последний снимок параметров: смена означает смену тактовой частоты
        private SpeakerParameters fLastParameters;

        /**
         * Воспроизводит звук.
         *
         * @param buf буфер, содержащий звуковые данные
         * @param len длина звуковых данных (нужно соблюдать условие len <= SDL.getBufferSize())
         */
        void playSound(final byte[] buf, final int len) {
            if (len > 0) {
                // Если запущен SDL:
                if (fSDL.isActive()) {
                    // - ждем пока в SDL освободится место под сэмплы
                    while (fSDL.available() < len) {
                        try {
                            Thread.sleep(1L);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    // - отправляем сэмплы на воспроизведение
                    fSDL.write(buf, 0, len);
                } else {
                    // Иначе запускаем SDL и отправляем сэмплы на воспроизведение
                    fSDL.start();
                    fSDL.write(buf, 0, len);
                }
            }
        }

        /**
         * Показывает активен звуковой процессор или нет.
         *
         * @return - true = звуковой процессор активен
         */
        boolean isRunning() {
            return fRunning;
        }

        /**
         * Показывает занят звуковой процессор или нет.
         *
         * @return - true = звуковой процессор занят
         */
        boolean isBusy() {
            return fBusy;
        }

        /**
         * Корректирует коэффициент синхронизации по фактическому темпу машины
         * за прошедшее окно измерения.
         *
         * @param parameters     текущие номинальные параметры разбивки на сэмплы
         * @param producedFrames количество сэмплов, отправленных в SDL с начала воспроизведения
         */
        void adjustGain(final SpeakerParameters parameters, final long producedFrames) {
            final long nowCycles = fGen.getCyclesCounter    ();
            final long nowFrames = fSDL.getLongFramePosition();
            // Первое обращение только открывает окно: внутри окна и машина,
            // и воспроизведение должны работать установленно
            if (fRateFrames == WINDOW_UNSET) {
                fRateCycles =         nowCycles;
                fRateNanos  = System.nanoTime();
                fRateFrames =         nowFrames;
                fRateChunks = 0;
                return;
            }
            if (++fRateChunks < DRC_WINDOW_PROBES) {
                return;
            }
            fRateChunks = 0;
            final long nowNanos =       System.nanoTime();
            final long dCycles  = nowCycles - fRateCycles;
            // Воспроизведение не идет или машина почти не тикала - окно пропускается
            if (!fSDL.isActive() || (dCycles < (parameters.fBufCyclesTime * DRC_MIN_PULSES))) {
                fRateCycles = nowCycles;
                fRateNanos  = nowNanos ;
                fRateFrames = nowFrames;
                return;
            }
            // Фактический темп машины против номинального - он и есть искомый коэффициент
            // (шкала SDL не участвует: ее позиция фреймов груба). Счетчик тактов квантуется
            // пульсами, поэтому окно длинное, а слежение медленное
            final long  dNanos   = nowNanos - fRateNanos;
                  float measured = (float) (dNanos / ((double) dCycles * parameters.fNanosPerCycle));
            // Подтяжка запаса сэмплов гасит остаточный сдвиг шкал,
            // который слежение за темпом оставляет постоянным смещением
            final float err = (BUF_SAMPLES_TIME - (producedFrames - nowFrames)) / (float) BUF_SAMPLES_TIME;
            measured *=  1F + (DRC_LEVEL_TRIM   * Math.clamp(err, -DRC_TRIM_LIMIT, DRC_TRIM_LIMIT));
            // Плавное слежение - скачкообразная правка слышима как чирп
            fGain = Math.clamp(fGain + (DRC_TRACKING * (measured - fGain)), DRC_GAIN_MIN, DRC_GAIN_MAX);
            // Окно перезапускается от текущих показаний
            fRateCycles = nowCycles;
            fRateNanos  = nowNanos ;
            fRateFrames = nowFrames;
        }

        @Override
        public void run() {
            int     samples  ;
            int     halfCycle;
            int     index    = 0 ;
            float   positive = 0F;
            float   negative = 0F;
            boolean bit      = false;
            long    samplesCounter = fSDL.getLongFramePosition();

            try {
                for (; ; ) {
                    // Обращение к параметрам только в начале цикла
                    final SpeakerParameters parameters = fParameters.get();
                    // Смена снимка = смена частоты: якорям нельзя охватывать оба режима,
                    // окно открывается заново
                    if (parameters != fLastParameters) {
                        fLastParameters = parameters  ;
                        fRateFrames     = WINDOW_UNSET;
                    }

                    // Номинальные параметры, умноженные на коэффициент; амплитудный фактор
                    // делится на него, чтобы размах не зависел от подстройки. Подстройка
                    // подхватывается со следующей итерации внешнего цикла
                    final float cyclesPerSample     = parameters.fCyclesPerSample     * fGain;
                    final float halfCyclesPerSample = parameters.fHalfCyclesPerSample * fGain;
                    final float audioLevelFactor    = parameters.fAudioLevelFactor    / fGain;

                    // Проверка по времени, а не по границам порций: в установившемся
                    // режиме порции уходят мелкими довесками мимо границы буфера
                    final long probeNanos = System.nanoTime();
                    if (probeNanos >= fNextProbeNanos) {
                        fNextProbeNanos = probeNanos + DRC_PROBE_NANOS;
                        adjustGain(parameters, samplesCounter);
                    }

                    // Если очередь пуста -
                    if (fSoundQueue.isEmpty()) {
                        // и если остались сэмплы в буфере -
                        if (index > 0) {
                            // выполняем воспроизведение оставшихся сэмплов
                            playSound(fBuf, index);
                            // увеличиваем счетчик сэмплов
                            samplesCounter += index;
                            index = 0;
                            continue ;
                        }
                        // Вычисляем примерное количество невоспроизведенных сэмплов
                        samples = (int) (samplesCounter - fSDL.getLongFramePosition());
                        // Если воспроизведение завершилось - ждем звуковые данные
                        if (samples <= 0) {
                            // -= Обработка звука завершена =-
                            fRunning = false;
                            // Если SDL активен:
                            if (fSDL.isActive()) {
                                // - устанавливаем состояние "Звуковой процессор занят"
                                fBusy = true;
                                // - ожидаем полного завершения воспроизведения
                                fSDL.drain();
                                // - сбрасываем все данные в буфере SDL
                                fSDL.flush();
                                // - останавливаем SDL
                                fSDL.stop ();
                                // - устанавливаем состояние "Звуковой процессор не занят"
                                fBusy = false;
                            }
                            // Если было прерывание потока - выходим из цикла
                            if (Thread.currentThread().isInterrupted()) {
                                break;
                            }
                            // Переводим поток в ожидание
                            synchronized (fMutex) {
                                while (fSoundQueue.isEmpty()) {
                                    fMutex.wait();
                                }
                            }
                            // -= Обработка звука возобновлена =-
                            fRunning = true;
                            // Сбрасываем счетчики полупериодов
                            positive = negative = 0F;
                            // Читаем текущее значение счетчика сэмплов SDL
                            samplesCounter = fSDL.getLongFramePosition();
                            // Синхронизация заново: номинальный коэффициент, окно закрыто
                            fGain       = GAIN_NEUTRAL;
                            fRateFrames = WINDOW_UNSET;
                            // Перед обработкой звуковых данных, заполняем очередь до значения fBufCyclesTime
                            for (long endTime = fGen.getCyclesCounter() + parameters.fBufCyclesTime - fSoundQueue.getTime(), timeLeft;
                                 !fGen.isPaused() && ((timeLeft = Math.min(endTime - fGen.getCyclesCounter(), parameters.fBufCyclesTime - fSoundQueue.getTime())) > 0); ) {
                                if (timeLeft >= ClockSpeedGenerator.CYCLES) {
                                    Thread.sleep(1L);
                                } else {
                                    Thread.onSpinWait();
                                }
                            }
                        } else {
                            // Иначе - отправляем поток спать на 1мс для освобождения ядра процессора от 100% загрузки
                            if (samples >= SAMPLES_PER_2MS) {
                                Thread.sleep(1L);
                            }
                        }
                    } else {
                        // Иначе, инвертируем бит для перехода к следующему звуковому полупериоду
                        bit = !bit;
                        // Если очередь не пуста - извлекаем полупериод из очереди
                        halfCycle = fSoundQueue.pollInt();
                        // Разбиваем полупериод из очереди на семплы
                        if (bit) {
                            positive += (float) halfCycle;
                        } else {
                            negative += (float) halfCycle;
                        }
                        for (; positive + negative >= cyclesPerSample; index++) {
                            // Выполняем воспроизведение, если буфер заполнен сэмплами до значения BUF_SAMPLES_TIME
                            // (или до fBufSize, если BUF_SAMPLES_TIME > fBufSize)
                            if (index == Math.min(BUF_SAMPLES_TIME, fBufSize)) {
                                // Подстройка коэффициента синхронизации - до отправки порции:
                                // запас сэмплов меряется по уже отправленному
                                adjustGain(parameters, samplesCounter);
                                playSound (fBuf, index);
                                // увеличиваем счетчик сэмплов
                                samplesCounter += index;
                                index = 0;
                            }
                            // Амплитуду каждого сэмпла считаем как среднее арифметическое значений на участке CYCLES_PER_SAMPLE
                            if (bit) {
                                fBuf[index] = (byte) Math.round((halfCyclesPerSample - negative) * audioLevelFactor);
                                positive   -= cyclesPerSample - negative;
                                negative    = 0F;
                            } else {
                                fBuf[index] = (byte) Math.round((positive - halfCyclesPerSample) * audioLevelFactor);
                                negative   -= cyclesPerSample - positive;
                                positive    = 0F;
                            }
                        }
                    }
                }
            } catch (InterruptedException _) {
                // Restore the interrupted status
                Thread.currentThread().interrupt();
            }
        }
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    /**
     * Конструктор.
     *
     * @param gen ссылка на объект класса ClockSpeedGenerator - "Тактовый генератор"
     * @throws LineUnavailableException if a matching source data line
     *                                  is not available due to resource restrictions
     */
    public Speaker(@NotNull ClockSpeedGenerator gen) throws LineUnavailableException {
        // Устанавливаем ссылку на тактовый генератор
        fGen = gen;
        // Инициализируем и открываем SDL
        final AudioFormat af = new AudioFormat(SAMPLE_RATE, 8, 1, true, false);
        fSDL = AudioSystem.getSourceDataLine(af);
        fSDL.open(af);
        // Инициализируем Mutex
        fMutex = new Object();
        // Создаем очередь под звуковые полупериоды
        fSoundQueue = new SoundQueue();
        // Создаем звуковой процессор, который выполняет обработку очереди звуковых полупериодов (разбивку на сэмплы и воспроизведение)
        fSoundProcessor = new SoundProcessor();

        fPrevTime   = new AtomicLong   (0L);
        // Инициализируем флаг текущий бит
        fCurBit     = new AtomicBoolean(true );
        fCurBit8255 = new AtomicBoolean(false);
        fCurBit8253 = new AtomicBoolean(false);
        // Инициализируем параметры Speaker-а из тактового генератора
        fParameters = new AtomicReference<>(new SpeakerParameters(gen));

        // Запускаем звуковой процессор
        new Thread(fSoundProcessor).start();
    }

    /**
     * Отправляет звуковые данные на воспроизведение.
     */
    private void play() {
        // Эмулируем соединение выходов ВВ55 и ВИ53
        boolean curBit = !(fCurBit8255.get() || fCurBit8253.get());
        if (fCurBit.get()  ^  curBit) {
            fCurBit.getAndSet(curBit);

            // Замеряем время звукового полупериода в тактах тактового генератора
            final SpeakerParameters parameters    = fParameters.get();
            final long              cyclesCounter = fGen.getCyclesCounter();
            final long              halfCycle     = cyclesCounter - fPrevTime.getAndSet(cyclesCounter);

            if (fSoundProcessor.isRunning()) {
                if (halfCycle <= parameters.fMaxHalfCycle) {
                    fSoundQueue.offerInt((int) halfCycle);
                }
            } else {
                if (halfCycle <= parameters.fBegHalfCycle) {
                    // Ждем готовности звукового процессора
                    if (fSoundProcessor.isBusy()) {
                        for (int t = BUF_TIME; fSoundProcessor.isBusy() && (t > 0); t--) {
                            try {
                                Thread.sleep(1L);
                            } catch (InterruptedException _) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                    fSoundQueue.offerInt((int) halfCycle);
                    // Запускаем звуковой процессор
                    synchronized (fMutex) {
                        fMutex.notifyAll();
                    }
                }
            }
        }
    }

    /**
     * Воспроизводит звуковые данные, поступающие из порта КР580ВВ55А.
     *
     * @param bit бит, поступающий с вывода C5 порта ВВ55
     */
    public void play8255(boolean  bit) {
        if (fCurBit8255.get()  ^  bit) {
            fCurBit8255.getAndSet(bit);
            play();
        }
    }

    /**
     * Воспроизводит звуковые данные, поступающие от таймера КР580ВИ53.
     *
     * @param bit бит, поступающий с выхода таймера ВИ53
     */
    public void play8253(boolean  bit) {
        if (fCurBit8253.get()  ^  bit) {
            fCurBit8253.getAndSet(bit);
            play();
        }
    }

    /**
     * Сбрасывает Speaker.
     */
    @Override
    public void reset(boolean clear) {
        // Очищаем очередь
        if (clear) {
            fSoundQueue.clear();
        }
        // Сбрасываем сохраненное время
          fPrevTime.getAndSet(0);
        // Устанавливаем выходной бит, согласно схеме ПК "Специалист MX"
            fCurBit.getAndSet(true );
        // Сбрасываем биты звуковых устройств
        fCurBit8255.getAndSet(false);
        fCurBit8253.getAndSet(false);
    }

    /**
     * Закрывает SDL.
     */
    @Override
    public void close() {
        // Очищаем очередь
        fSoundQueue.clear();
        // Ожидаем завершения работы звукового процессора
        if (fSoundProcessor.fRunning || fSoundProcessor.fBusy) {
            for (int t = BUF_TIME; (fSoundProcessor.fRunning || fSoundProcessor.fBusy) && (t > 0); t--) {
                try {
                    Thread.sleep(1L);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        // Закрываем SDL
        fSDL.close();
    }

    @Override
    public void update() {
        fParameters.getAndSet(new SpeakerParameters(fGen));
    }

    private static class SpeakerParameters {
        private static final float NANOS_PER_SECOND = 1_000_000_000F; // Наносекунд в секунде

        // Параметры для разбивки на сэмплы
        private final float fCyclesPerSample    ;
        private final float fHalfCyclesPerSample;
        // Параметры для отбора полупериодов
        private final int   fBegHalfCycle       ;
        private final int   fMaxHalfCycle       ;
        // Параметры для задания времени наполнения буфера
        private final long  fBufCyclesTime      ;
        // Прочие Параметры
        private final float fAudioLevelFactor   ;
        // Наносекунд на такт - масштаб для измерения фактического темпа машины
        private final float fNanosPerCycle      ;

        public SpeakerParameters(@NotNull ClockSpeedGenerator gen) {
            this.fCyclesPerSample     =  gen.getClockSpeed()  / SAMPLE_RATE;
            this.fHalfCyclesPerSample = this.fCyclesPerSample /  2;
            // Стартовая максимальная длина полупериода (частота от 20Гц)
            this.fBegHalfCycle        =  gen.getClockSpeed()  / 40;
            // Максимальная длина полупериода для воспроизведения пауз без искажений (от 2Гц)
            this.fMaxHalfCycle        =  gen.getClockSpeed()  /  4;
            // Время наполнения буфера в тактах
            this.fBufCyclesTime       = (gen.getClockSpeed()  * (long) BUF_TIME) / 1000;
            // Уровень громкости 25%
            this.fAudioLevelFactor    = (128 / this.fHalfCyclesPerSample) * 0.25F;
            // Наносекунды на такт
            this.fNanosPerCycle       = NANOS_PER_SECOND / gen.getClockSpeed();
        }
    }
}