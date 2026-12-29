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
                            // Перед обработкой звуковых данных, заполняем очередь до значения fBufCyclesTime
                            for (long endTime = fGen.getCyclesCounter() + parameters.fBufCyclesTime - fSoundQueue.getTime(), timeLeft;
                                 (timeLeft = Math.min(endTime - fGen.getCyclesCounter(), parameters.fBufCyclesTime - fSoundQueue.getTime())) > 0;) {
                                if (timeLeft >= ClockSpeedGenerator.CYCLES) {
                                    Thread.sleep(1L);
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
                        for (; positive + negative >= parameters.fCyclesPerSample; index++) {
                            // Выполняем воспроизведение, если буфер заполнен сэмплами до значения BUF_SAMPLES_TIME (или до fBufSize, если BUF_SAMPLES_TIME > fBufSize)
                            if (index == Math.min(BUF_SAMPLES_TIME, fBufSize)) {
                                playSound(fBuf, index);
                                // увеличиваем счетчик сэмплов
                                samplesCounter += index;
                                index = 0;
                            }
                            // Амплитуду каждого сэмпла считаем как среднее арифметическое значений на участке CYCLES_PER_SAMPLE
                            if (bit) {
                                fBuf[index] = (byte) Math.round((parameters.fHalfCyclesPerSample - negative) * parameters.fAudioLevelFactor);
                                positive -= parameters.fCyclesPerSample - negative;
                                negative = 0F;
                            } else {
                                fBuf[index] = (byte) Math.round((positive - parameters.fHalfCyclesPerSample) * parameters.fAudioLevelFactor);
                                negative -= parameters.fCyclesPerSample - positive;
                                positive = 0F;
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
                } catch (InterruptedException e) {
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
        }
    }
}