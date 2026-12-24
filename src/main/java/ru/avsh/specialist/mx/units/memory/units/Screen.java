package ru.avsh.specialist.mx.units.memory.units;

import javafx.animation.AnimationTimer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import ru.avsh.specialist.mx.units.types.MemoryUnit;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Адресуемое устройство "Экран 'Специалиста MX'".
 *
 * @author -=AVSh=-
 */
public class Screen extends WritableImage implements MemoryUnit {
    // Таблица цветов A_R_G_B: 8 цветов RGB, коды 8...F - те же цвета с добавленной яркостью
    private static final int[] COLORS = {
            0xFF_00_00_00, 0xFF_00_00_FF, 0xFF_00_FF_00, 0xFF_00_FF_FF,
            0xFF_FF_00_00, 0xFF_99_00_FF, 0xFF_97_47_06, 0xFF_FF_FF_FF,
            0xFF_20_20_20, 0xFF_20_20_FF, 0xFF_20_FF_20, 0xFF_20_FF_FF,
            0xFF_FF_20_20, 0xFF_CC_66_FF, 0xFF_FF_FF_00, 0xFF_FF_FF_FF
    };

    public static final int SCREEN_WIDTH  =  384;
    public static final int SCREEN_HEIGHT =  256;
    public static final int DEFAULT_COLOR = 0xF0; // CL_WHITE / CL_BLACK по умолчанию

    private static final int BUFFER_SIZE  = SCREEN_HEIGHT * SCREEN_WIDTH;
    private static final int STORAGE_SIZE = BUFFER_SIZE >> 3;

    private final AtomicBoolean fEnable ;
    private final AtomicBoolean fChanges;
    private final AtomicBoolean fColorChangeEnable;

    private final AtomicInteger fFgColor;
    private final AtomicInteger fBgColor;

    private final byte[]         fImageBuffer;
    private final byte[]         fColorBuffer;
    private final AnimationTimer fAnimationTimer;

    public Screen() {
        super(SCREEN_WIDTH, SCREEN_HEIGHT);

        fEnable            = new AtomicBoolean(true );
        fChanges           = new AtomicBoolean(false);
        fColorChangeEnable = new AtomicBoolean(true );

        fFgColor = new AtomicInteger();
        fBgColor = new AtomicInteger();
        setColor(DEFAULT_COLOR);

        final PixelWriter             pixelWriter = this.getPixelWriter();
        final PixelFormat<ByteBuffer> pixelFormat = PixelFormat.createByteIndexedInstance(COLORS);

        fImageBuffer    = new byte[ BUFFER_SIZE];
        fColorBuffer    = new byte[STORAGE_SIZE];
        fAnimationTimer = new AnimationTimer() {
            @Override
            public void handle(long now) {
                if (fChanges.getAndSet(false)) {
                    pixelWriter.setPixels(0, 0, SCREEN_WIDTH, SCREEN_HEIGHT, pixelFormat, fImageBuffer, 0, SCREEN_WIDTH);
                }
            }
        };
        fAnimationTimer.start();
    }

    @Override
    public int storageSize() {
        return STORAGE_SIZE;
    }

    @Override
    public void writeByte(int address, int value) {
        if (fEnable.get() && (address >= 0) && (address < STORAGE_SIZE)) {
            fChanges.getAndSet(true);

            for (int idx  = (SCREEN_WIDTH * (address & 0xFF)) + ((address >> 5) & 0xFFFFFFF8),
                     end  = idx + 8,
                     mask = 0x80; idx < end; idx++, mask >>= 1) {

                final int fgColor;
                final int bgColor;
                if (fColorChangeEnable.get()) {
                    fgColor = fFgColor.get();
                    bgColor = fBgColor.get();
                    fColorBuffer[address] = (byte) ((fgColor << 4) | bgColor);
                } else {
                    final byte color = fColorBuffer[address];
                    fgColor = (color & 0xF0) >> 4;
                    bgColor =  color & 0x0F;
                }

                fImageBuffer[idx] = (byte) (((value & mask) == 0) ? bgColor : fgColor);
            }
        }
    }

    @Override
    public void reset(boolean clear) {
        setColor(DEFAULT_COLOR);

                   fEnable.getAndSet(true );
                  fChanges.getAndSet(false);
        fColorChangeEnable.getAndSet(true );

        if (clear) {
            Arrays.fill(fImageBuffer, (byte) 0);
            Arrays.fill(fColorBuffer, (byte) DEFAULT_COLOR);
            // Сброс снял отложенную перерисовку — без этой пометки очищенный буфер
            // попал бы на экран только после следующей записи процессора в видеопамять.
            fChanges.set(true);
        }
    }

    @Override
    public void close() {
        fAnimationTimer.stop();
    }

    /**
     * Устанавливает цвет изображения/фона.
     *
     * @param color старший полубайт - цвет изображения, младший полубайт - цвет фона
     */
    public void setColor(int color) {
        fFgColor.getAndSet((color & 0xF0) >> 4);
        fBgColor.getAndSet( color & 0x0F);
    }

    /**
     * Включает/отключает вывод на экран.
     *
     * @param value true - включает, false - отключает
     */
    void setEnable(boolean value) {
        fEnable.getAndSet( value);
    }

    /**
     * Включает/отключает изменение цвета на экране.
     *
     * @param value  true - включает, false - отключает
     */
    public void setColorChangeEnable(boolean value) {
        fColorChangeEnable.getAndSet(        value);
    }
}