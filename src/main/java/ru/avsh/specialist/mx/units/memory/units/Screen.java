package ru.avsh.specialist.mx.units.memory.units;

import javafx.animation.AnimationTimer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import ru.avsh.specialist.mx.units.types.MemoryUnit;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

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

    private final AtomicBoolean fChanges = new AtomicBoolean(false);

    private volatile boolean fEnable            = true;
    private volatile boolean fColorChangeEnable = true;
    private volatile int     fColor             = DEFAULT_COLOR;

    private final byte[]         fImageBuffer;
    private final byte[]         fColorBuffer;
    private final AnimationTimer fAnimationTimer;

    public Screen() {
        super(SCREEN_WIDTH, SCREEN_HEIGHT);

        final PixelWriter             pixelWriter = this.getPixelWriter();
        final PixelFormat<ByteBuffer> pixelFormat = PixelFormat.createByteIndexedInstance(COLORS);

        fImageBuffer    = new byte[ BUFFER_SIZE];
        fColorBuffer    = new byte[STORAGE_SIZE];
        Arrays.fill(fColorBuffer, (byte) DEFAULT_COLOR);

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
        if (fEnable && (address >= 0) && (address < STORAGE_SIZE)) {
            final int color;
            if (fColorChangeEnable) {
                color = fColor;
                fColorBuffer[address] = (byte) color;
            } else {
                color = fColorBuffer[address] & 0xFF;
            }

            final byte   fg  = (byte) (color >>>  4);
            final byte   bg  = (byte) (color & 0x0F);
            final byte[] buf = fImageBuffer;
            final int    idx = (SCREEN_WIDTH * (address & 0xFF)) + ((address >> 5) & 0xFFFFFFF8);

            buf[idx    ] = ((value & 0x80) == 0) ? bg : fg;
            buf[idx + 1] = ((value & 0x40) == 0) ? bg : fg;
            buf[idx + 2] = ((value & 0x20) == 0) ? bg : fg;
            buf[idx + 3] = ((value & 0x10) == 0) ? bg : fg;
            buf[idx + 4] = ((value & 0x08) == 0) ? bg : fg;
            buf[idx + 5] = ((value & 0x04) == 0) ? bg : fg;
            buf[idx + 6] = ((value & 0x02) == 0) ? bg : fg;
            buf[idx + 7] = ((value & 0x01) == 0) ? bg : fg;

            if (!fChanges.get()) {
                fChanges.set(true);
            }
        }
    }

    @Override
    public void reset(boolean clear) {
        fColor             = DEFAULT_COLOR;
        fEnable            = true;
        fColorChangeEnable = true;

        if (clear) {
            Arrays.fill(fImageBuffer, (byte) 0);
            Arrays.fill(fColorBuffer, (byte) DEFAULT_COLOR);
            fChanges.set(true);
        } else {
            fChanges.set(false);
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
        fColor = color & 0xFF;
    }

    /**
     * Включает/отключает вывод на экран.
     *
     * @param value true - включает, false - отключает
     */
    void setEnable(boolean value) {
        fEnable = value;
    }

    /**
     * Включает/отключает изменение цвета на экране.
     *
     * @param value true - включает, false - отключает
     */
    public void setColorChangeEnable(boolean value) {
        fColorChangeEnable = value;
    }
}