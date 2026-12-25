package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.Nullable;

import java.io.Serial;

/**
 * Ошибка трансляции ассемблера с привязкой к строке исходника.
 *
 * @author AVSh
 */
public final class AsmError extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    /** Вид ошибки: неразрешённая ссылка на ещё не определённый символ. */
    public static final int KIND_UNKNOWN_SYMBOL = 1;
    /** Вид ошибки: обычная диагностика (неверный операнд, синтаксис, диапазон). */
    public static final int KIND_PLAIN          = 0;

    private final int fLine;
    private final int fKind;

    /**
     * Создаёт ошибку трансляции.
     *
     * @param line    номер строки исходника (с единицы)
     * @param message текст диагностики
     */
    public AsmError(final int line, final String message) {
        this(line, message, KIND_PLAIN);
    }

    /**
     * Создаёт ошибку трансляции с указанием вида.
     *
     * @param line    номер строки исходника (с единицы)
     * @param message текст диагностики
     * @param kind    вид ошибки: {@link #KIND_PLAIN} или {@link #KIND_UNKNOWN_SYMBOL}
     */
    public AsmError(final int line, final String message, final int kind) {
        super("строка " + line + ": " + message);
        fLine = line;
        fKind = kind;
    }

    /**
     * Номер строки исходника, породившей ошибку.
     *
     * @return номер строки (с единицы)
     */
    public int getLine() {
        return fLine;
    }

    /**
     * Вид ошибки.
     *
     * @return {@link #KIND_PLAIN} или {@link #KIND_UNKNOWN_SYMBOL}
     */
    public int getKind() {
        return fKind;
    }

    /**
     * Проверяет, является ли ошибка неразрешённой ссылкой на символ.
     *
     * @return true = ссылка на ещё не определённый символ
     */
    public boolean isUnknownSymbol() {
        return fKind == KIND_UNKNOWN_SYMBOL;
    }

    @Nullable
    @Override
    public synchronized Throwable fillInStackTrace() {
        // Трассировка не нужна: ассемблер всегда печатает строку и текст ошибки.
        return this;
    }
}
