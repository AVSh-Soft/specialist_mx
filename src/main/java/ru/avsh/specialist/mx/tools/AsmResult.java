package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Map;

/**
 * Результат трансляции ассемблера ({@link Asm8080} или {@link AsmZ80}):
 * непрерывный бинарный образ, адрес загрузки, таблица символов, листинг,
 * список диагностических ошибок и счётчик перезаписанных адресов.
 *
 * @author AVSh
 */
public final class AsmResult {

    private final byte[]               fImage      ;
    private final int                  fOrigin     ;
    private final Map<String, Integer> fSymbols    ;
    private final List<String>         fListing    ;
    private final List<String>         fErrors     ;
    private final int                  fOverwritten;

    AsmResult(final byte @NotNull []               image      ,
              final int                            origin     ,
              final @NotNull Map<String, Integer>  symbols    ,
              final @NotNull List<String>          listing    ,
              final @NotNull List<String>          errors     ,
              final int                            overwritten) {

        fImage       = image      ;
        fOrigin      = origin     ;
        fSymbols     = symbols    ;
        fListing     = listing    ;
        fErrors      = errors     ;
        fOverwritten = overwritten;
    }

    /**
     * Бинарный образ: непрерывный блок от {@link #getOrigin()} до конца.
     *
     * @return байты образа (валидны только при {@link #isOk()})
     */
    public byte @NotNull [] getImage() {
        return fImage;
    }

    /**
     * Адрес первого байта образа (минимальный использованный адрес).
     *
     * @return адрес начала образа
     */
    public int getOrigin() {
        return fOrigin;
    }

    /**
     * Таблица символов: имя — значение (сортировка по имени).
     *
     * @return карта символов
     */
    @NotNull
    public Map<String, Integer> getSymbols() {
        return fSymbols;
    }

    /**
     * Строки листинга (без заголовка с именем файла).
     *
     * @return строки листинга
     */
    @NotNull
    public List<String> getListing() {
        return fListing;
    }

    /**
     * Список ошибок трансляции; пуст — трансляция успешна.
     *
     * @return сообщения об ошибках
     */
    @NotNull
    public List<String> getErrors() {
        return fErrors;
    }

    /**
     * Число адресов, записанных повторно при сборке образа; у каждой
     * перезаписи в листинге стоит пометка «;!!! перезапись», итоговая
     * сумма дублируется в строке {@code OK}.
     *
     * @return число перезаписанных адресов (0 — их нет)
     */
    public int getOverwritten() {
        return fOverwritten;
    }

    /**
     * Успешность трансляции.
     *
     * @return {@code true}, если ошибок нет и образ собран
     */
    public boolean isOk() {
        return fErrors.isEmpty();
    }
}
