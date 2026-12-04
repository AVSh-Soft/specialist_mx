package ru.avsh.specialist.mx.gui.utils;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Утилиты для диалогов выбора файлов.
 *
 * @author -=AVSh=-
 */
public final class FileChooserUtil {

    private FileChooserUtil() {
        //
    }

    /**
     * Раскрывает каждую маску вида "*.ext" во все комбинации регистра букв расширения.
     *
     * <p>В GTK-диалоге Linux (в отличие от Windows и macOS) сопоставление маски с именем
     * файла строго по регистру: под маской "*.fdi" файл "IMAGE.FDI" не виден. У JavaFX
     * FileChooser нет возможности подставить собственное сопоставление, поэтому совокупность
     * вариантов регистра — простой способ сделать фильтр регистронезависимым на всех
     * платформах: в выпадающем списке диалога видно только описание фильтра, а лишние
     * варианты на Windows и macOS безвредны.</p>
     *
     * <p>Варианты порождаются рекурсивным обходом с общим префиксом и откатом: строк
     * маски длиной k букв получается ровно 2^k, промежуточные копии не создаются,
     * повторы и сортировка не требуются. Вызовы проекта передают константы не длиннее
     * трёх букв, поэтому набор вариантов остаётся коротким.</p>
     *
     * @param masks исходные маски вида "*.odi"
     * @return те же маски со всеми комбинациями регистра букв расширения
     */
    public static String[] allCaseVariants(final String... masks) {
        final List<String> variants = new ArrayList<>();
        for (final String mask : masks) {
            expand(mask.toCharArray(), 0, new StringBuilder(mask.length()), variants);
        }
        return variants.toArray(new String[0]);
    }

    /**
     * Дописывает в накопитель все варианты регистра хвоста маски поверх общего префикса.
     *
     * @param chars    символы исходной маски
     * @param index    обрабатываемая позиция
     * @param prefix   общий префикс текущей ветви вариантов
     * @param variants накопитель готовых вариантов
     */
    private static void expand(final char[] chars,
                               final int    index,
                               final @NotNull StringBuilder prefix,
                               final @NotNull List<String>  variants) {

        if (index == chars.length) {
            variants.add(prefix.toString());
            return;
        }

        final char current = chars[index];
        if (Character.isLetter(current)) {
            prefix.append(Character.toLowerCase(current));
            expand(chars, index + 1, prefix, variants);
            prefix.setLength(prefix.length() - 1);

            prefix.append(Character.toUpperCase(current));
        } else {
            prefix.append(current);
        }

        expand(chars, index + 1, prefix, variants);
        prefix.setLength(prefix.length() - 1);
    }
}
