package ru.avsh.specialist.mx.units;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import ru.avsh.specialist.mx.cpm.TestHelper;
import ru.avsh.specialist.mx.units.memory.MemoryManager;
import ru.avsh.specialist.mx.units.memory.units.FloppyDiskController;
import ru.avsh.specialist.mx.units.memory.units.FloppyDiskControllerPort;
import ru.avsh.specialist.mx.units.memory.units.SimpleMemory;
import ru.avsh.specialist.mx.units.types.CpuCore;
import ru.avsh.specialist.mx.utils.FloppyDiskImage;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Самопроверка контроллера НГМД через настоящий i8080: собранный на месте CP/M-пробник
 * (FDCPROBE.COM) исполняется процессором на стенде "память + FloppyDiskController +
 * FloppyDiskControllerPort", где ВГ93 отображён на память по адресам реальной машины
 * (0xFFE8 - регистры, 0xFFF0 - служебные порты). BDOS эмулируется перехватом вызова
 * по адресу 5 - как в {@link TestHelper}.
 *
 * <p>Пробник гоняет команды TYPE I/II по синтетическому FDI (дорожка 5, обе стороны,
 * по 5 секторов по 1024): чтение, сравнение сторон (биты 3/1 команды), запрос удалённых
 * записей (бит 0), запись и мультирекордную цепочку; по каждому тесту печатается строка
 * со статусом и вердиктом. Ожидаемый вывод сравнивается целиком. Проверенный бинарь
 * сохраняется в .gigacode/tmp/FDCPROBE.COM для живого прогона в эмуляторе.</p>
 *
 * @author GigaCode
 */
public final class FdcProbeSelfTest {
    private static int passed = 0;
    private static int failed = 0;

    // Адреса регистров ВГ93 и служебных портов в адресном пространстве памяти
    private static final int ADDR_FDC_CMD = 0xFFE8; // статус/команда
    private static final int ADDR_FDC_TRK = 0xFFE9; // дорожка
    private static final int ADDR_FDC_SEC = 0xFFEA; // сектор
    private static final int ADDR_FDC_DAT = 0xFFEB; // данные
    private static final int ADDR_AUX_SIDE = 0xFFF2; // выбор стороны
    private static final int ADDR_AUX_DRIVE = 0xFFF3; // выбор дисковода

    // Команды ВГ93 для пробника. Формат TYPE II: 1 m s E C a0/a:
    // m - бит 4 (мультирекорд), s - бит 3 (номер стороны для сравнения),
    // E - бит 2 (задержка загрузки головки), C - бит 1 (сравнивать сторону),
    // a0 - бит 0 у записи (метка удалённых данных) / признак удалённых у чтения.
    private static final int CMD_RESTORE = 0x00;
    private static final int CMD_SEEK = 0x10;
    private static final int CMD_READ = 0x80; // Чтение записи
    private static final int CMD_RD_COK = 0x82; // ... + сравнение со стороной 0 (s=0, C=1)
    private static final int CMD_RD_CW = 0x8A; // ... + сравнение со стороной 1 (s=1, C=1)
    private static final int CMD_RD_DEL = 0x81; // ... + бит 0 (запрос удалённых данных)
    private static final int CMD_RD_MULTI = 0x90; // ... + m=1 (мультирекорд)
    private static final int CMD_WRITE = 0xA0; // Запись записи
    private static final int CMD_WR_DEL = 0xA1; // ... + a0=1

    // Маски статуса: ошибки успешных сценариев (бит 0 busy снят ожиданием, бит 1 индексный - маской)
    private static final int MASK_RD_ERR = 0b0011_1101; // LostData/CRC/RNF/RecordType
    private static final int MASK_WR_ERR = 0b0111_1101; // ... + WriteProtect
    private static final int MASK_INDEX = 0b1111_1101; // убирает дрожащий индексный импульс Type I

    // Строки имён тестов: ровно 14 символов, используются и в бинаре, и в эталоне вывода
    private static final String S_BANNER = "FDCPROBE V1\r\n";
    private static final String S_RST = "RST           ";
    private static final String S_SEEK = "SEEK          ";
    private static final String S_T1 = "T1 RD PLAIN   ";
    private static final String S_T2 = "T2 RD CMPOK   ";
    private static final String S_T3 = "T3 RD WRONGSD ";
    private static final String S_T4 = "T4 RD SIDE1   ";
    private static final String S_T5 = "T5 RD DELBIT  ";
    private static final String S_T6 = "T6 WR PLAIN   ";
    private static final String S_T7 = "T7 RD BACK    ";
    private static final String S_T8 = "T8 WR BIT0    ";
    private static final String S_T9 = "T9 RB INTACT  ";
    private static final String S_TA = "TA MULTI      ";
    private static final String S_TB = "TB RD DELREC  ";
    private static final String S_TC = "TC RD DELNON  ";
    private static final String S_TD = "TD WR DELREC  ";
    private static final String S_TE = "TE RB DELREC  ";
    private static final String S_ST = "ST=";
    private static final String S_PASS = " PASS\r\n";
    private static final String S_FAIL = " FAIL\r\n";
    private static final String S_DONE = "DONE\r\n";

    /**
     * Конструктор не используется: класс запускается методом main.
     */
    private FdcProbeSelfTest() {
        //
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    // Микроассемблер i8080: поток байтов, метки, абсолютные 16-битные ссылки (LE)
    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=

    private static final class Asm {
        private final List<Integer> fBytes = new ArrayList<>();
        private final Map<String, Integer> fLabels = new HashMap<>();
        private final List<Map.Entry<Integer, String>> fFixups = new ArrayList<>();
        /**
         * Адрес загрузки образа: метки выдаются уже с этой базой.
         */
        private final int fOrg;

        Asm(final int org) {
            fOrg = org;
        }

        void db(final int... bytes) {
            for (final int item : bytes) {
                fBytes.add(item & 0xFF);
            }
        }

        void str(final @NotNull String text) {
            for (int i = 0; i < text.length(); i++) {
                fBytes.add(text.charAt(i) & 0xFF);
            }
        }

        void label(final @NotNull String name) {
            fLabels.put(name, fOrg + fBytes.size());
        }

        /**
         * Абсолютная 16-битная ссылка на метку (lo, hi).
         */
        private void refAddr(final @NotNull String label) {
            fFixups.add(new AbstractMap.SimpleEntry<>(fBytes.size(), label));
            db(0, 0);
        }

        /**
         * Абсолютная 16-битная константа (lo, hi).
         */
        private void constAddr(final int address) {
            db(address & 0xFF, (address >> 8) & 0xFF);
        }

        void jmp(final @NotNull String label) {
            db(0xC3);
            refAddr(label);
        }

        void jz(final @NotNull String label) {
            db(0xCA);
            refAddr(label);
        }

        void jnz(final @NotNull String label) {
            db(0xC2);
            refAddr(label);
        }

        void call(final @NotNull String label) {
            db(0xCD);
            refAddr(label);
        }

        void lxiDe(final int address) {
            db(0x11);
            constAddr(address);
        }

        void lda(final int address) {
            db(0x3A);
            constAddr(address);
        }

        void sta(final int address) {
            db(0x32);
            constAddr(address);
        }

        void lxiDeRef(final @NotNull String l) {
            db(0x11);
            refAddr(l);
        }

        void ldaRef(final @NotNull String l) {
            db(0x3A);
            refAddr(l);
        }

        void staRef(final @NotNull String l) {
            db(0x32);
            refAddr(l);
        }

        void lhldRef(final @NotNull String l) {
            db(0x2A);
            refAddr(l);
        }

        byte[] image() {
            for (final Map.Entry<Integer, String> fixup : fFixups) {
                final Integer target = fLabels.get(fixup.getValue());
                if (target == null) {
                    throw new IllegalStateException("Неизвестная метка: " + fixup.getValue());
                }
                fBytes.set(fixup.getKey(), target & 0xFF);
                fBytes.set(fixup.getKey() + 1, (target >> 8) & 0xFF);
            }
            final byte[] result = new byte[fBytes.size()];
            for (int i = 0; i < result.length; i++) {
                result[i] = fBytes.get(i).byteValue();
            }
            return result;
        }
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    // Программа пробника. Формула содержимого сектора в FDI и в пробнике единая:
    // байт i сектора r стороны h равен (i + r + (h << 6)) & 0xFF.
    // Регистры-соглашения: B - статус последней команды, C - накопленный вердикт,
    // HL/BC/E - параметры подпрограмм обмена. Статус хранится в ячейке STATP.
    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=

    private static byte[] buildProbe() {
        // .COM-файл CP/M грузится в TPA с адреса 0x0100 - от него считаются все метки
        final Asm a = new Asm(0x0100);

        a.label("start");
        // Свой стек и буфер вычисляем от базы BDOS (слово по адресу 6)
        a.db(0x2A);
        a.constAddr(0x0006);            // LHLD 6      -> HL = база BDOS
        a.lxiDe(0xFFE8);
        a.db(0x19);                // DAD D       -> HL = база - 0x18 (мод. 64К)
        a.db(0xF9);                                 // SPHL
        a.lxiDe(0xEA00);
        a.db(0x19);                // DAD D       -> HL = база - 0x1600 (мод. 64К)
        a.db(0x22);
        a.refAddr("bufp");              // SHLD BUFP
        // Дисковод A
        a.db(0xAF);                                 // XRA A
        a.sta(ADDR_AUX_DRIVE);
        // Заставка
        a.lxiDeRef("m_banner");
        a.call("prints");

        // --- RESTORE ---
        a.lxiDeRef("l_rst");
        a.call("prints");
        a.db(0xAF);                                 // XRA A
        a.sta(ADDR_FDC_CMD);                        // команда 0x00 "Восстановление"
        a.call("waitd");
        a.lda(ADDR_FDC_CMD);
        a.db(0xE6);
        a.db(MASK_INDEX);               // ANI - снять индексный импульс
        a.db(0x47);                                 // MOV B,A - статус к печати
        a.db(0xFE);
        a.db(0x04);                     // CPI 04 (Trk00)
        a.jz("rs_ok");
        a.db(0x37);                                 // STC
        a.jmp("rs_rep");
        a.label("rs_ok");
        a.db(0xB7);                                 // ORA A - CY=0
        a.label("rs_rep");
        a.call("report");

        // --- SEEK 5 ---
        a.lxiDeRef("l_seek");
        a.call("prints");
        // Регистр дорожки после RESTORE равен 0; SEEK сам шагает головой,
        // пока регистр дорожки не сравняется с регистром данных. Писать в него
        // целевую дорожку нельзя: контроллер решит, что он уже на месте.
        a.db(0xAF);
        a.sta(ADDR_FDC_TRK);            // регистр дорожки = 0
        a.db(0x3E);
        a.db(0x05);
        a.sta(ADDR_FDC_DAT);// MVI A,5 -> цель поиска
        a.db(0x3E);
        a.db(CMD_SEEK);
        a.sta(ADDR_FDC_CMD);
        a.call("waitd");
        a.lda(ADDR_FDC_CMD);
        a.db(0xE6);
        a.db(MASK_INDEX);               // флаги уже выставлены ANI
        a.jnz("sk_bad");
        a.db(0xAF);
        a.jmp("sk_rep");
        a.label("sk_bad");
        a.db(0x37);
        a.label("sk_rep");
        a.db(0x47);                                 // MOV B,A
        a.call("report");

        // Физическая сторона 0
        a.db(0xAF);
        a.sta(ADDR_AUX_SIDE);

        // --- T1: чтение обычное ---
        probeRead(a, "l_t1", CMD_READ, 1, 1);

        // --- T2: чтение со сравнением стороны 0 (совпадает) ---
        probeRead(a, "l_t2", CMD_RD_COK, 1, 1);

        // --- T3: сравнение стороны 0 при физической стороне 1 -> RNF ---
        a.lxiDeRef("l_t3");
        a.call("prints");
        a.db(0x3E);
        a.db(0x01);
        a.sta(ADDR_AUX_SIDE);   // физическая сторона 1
        a.db(0x3E);
        a.db(0x01);
        a.sta(ADDR_FDC_SEC);
        a.db(0xAF);
        a.db(0x5F);                         // E=0 - фазы данных нет
        a.db(0x3E);
        a.db(CMD_RD_COK);
        a.call("rwcmd");                                // фазы данных нет
        a.call("expectRnf");
        a.call("report");

        // --- T4: чтение стороны 1 со сравнением стороны 1 ---
        a.db(0x3E);
        a.db(0x01);
        a.sta(ADDR_AUX_SIDE);   // физическая сторона 1
        probeRead(a, "l_t4", CMD_RD_CW, 1, 1 + 0x40);
        a.db(0xAF);
        a.sta(ADDR_AUX_SIDE);               // назад на сторону 0

        // --- T5: чтение с битом 0 по обычной записи -> RNF ---
        probeReadNoVerify(a, "l_t5", CMD_RD_DEL, 1);

        // --- T6: запись обычная в сектор 2 ---
        a.lxiDeRef("l_t6");
        a.call("prints");
        a.db(0x3E);
        a.db(0x02);
        a.sta(ADDR_FDC_SEC);
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);                // LXI B,1024
        a.db(0x3E);
        a.db(0x02);                         // MVI A,2 - seed
        a.call("fill");
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);
        a.db(0x1E);
        a.db(0x01);                         // MVI E,1 - фаза записи
        a.db(0x3E);
        a.db(CMD_WRITE);
        a.call("rwcmd");                                // B = итоговый статус
        a.db(0x78);                                     // MOV A,B
        a.db(0xE6);
        a.db(MASK_WR_ERR);
        a.jz("t6_ok");
        a.db(0x37);                                     // STC
        a.jmp("t6_rep");
        a.label("t6_ok");
        a.db(0xB7);                                     // ORA A - CY=0
        a.label("t6_rep");
        a.call("report");                               // печатает B - реальный статус

        // --- T7: контрольное чтение записанного ---
        probeRead(a, "l_t7", CMD_READ, 2, 2);

        // --- T8: запись с битом 0 по обычной записи -> RNF, данные не портятся ---
        a.lxiDeRef("l_t8");
        a.call("prints");
        a.db(0x3E);
        a.db(0x02);
        a.sta(ADDR_FDC_SEC);
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);
        a.db(0x3E);
        a.db(0x02);
        a.call("fill");
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);
        a.db(0x1E);
        a.db(0x01);                         // MVI E,1 - фаза записи
        a.db(0x3E);
        a.db(CMD_WR_DEL);
        a.call("rwcmd");
        a.call("expectRnf");
        a.call("report");

        // --- T9: чтение сектора 2 - образ после отказа записи не изменился ---
        probeRead(a, "l_t9", CMD_READ, 2, 2);

        // --- TA: мультирекордное чтение секторов 1..5 ---
        a.lxiDeRef("l_ta");
        a.call("prints");
        a.db(0x3E);
        a.db(0x01);
        a.sta(ADDR_FDC_SEC);
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x1400);                // LXI B,5120
        a.db(0xAF);
        a.db(0x5F);                         // E=0 - фаза чтения
        a.db(0x3E);
        a.db(CMD_RD_MULTI);
        a.call("rwcmd");                                // B = итоговый статус
        a.lda(ADDR_FDC_CMD);
        a.staRef("statp");
        // Верификация пяти блоков по 1024 с seeds 1..5 (счётчик блоков - D: vfy
        // использует BC как счётчик байтов и обнуляет его, HL шагает по буферу, E - seed)
        a.lhldRef("bufp");
        a.db(0x16);
        a.db(0x05);                         // MVI D,5
        a.db(0x1E);
        a.db(0x01);                         // MVI E,1
        a.label("mv_loop");
        a.db(0x01);
        a.constAddr(0x0400);                // LXI B,1024
        a.call("vfy");                                  // CY = признак ошибки блока
        a.jnz("ta_bad");
        a.db(0x1C);                                     // INR E
        a.db(0x15);                                     // DCR D
        a.jnz("mv_loop");
        // Статус должен содержать RNF (естественное исчерпание цепочки)
        a.ldaRef("statp");
        a.db(0xE6);
        a.db(0x10);
        a.jz("ta_bad");
        // Регистр сектора после цепочки = 6
        a.lda(ADDR_FDC_SEC);
        a.db(0xFE);
        a.db(0x06);
        a.jnz("ta_bad");
        a.db(0xAF);
        a.jmp("ta_rep");
        a.label("ta_bad");
        a.db(0x37);
        a.label("ta_rep");
        a.ldaRef("statp");
        a.db(0x47);                                     // MOV B,A - статус к печати
        a.call("report");

        // --- TB: чтение реально удалённой записи с битом 0 -> успех + Record Type ---
        probeReadDeleted(a, "l_tb", CMD_RD_DEL, 6, 6);

        // --- TC: чтение удалённой записи без бита 0 -> RNF ---
        probeReadNoVerify(a, "l_tc", CMD_READ, 6);

        // --- TD: запись с битом 0 в удалённую запись -> успех, тип записи сохраняется ---
        a.lxiDeRef("l_td");
        a.call("prints");
        a.db(0x3E);
        a.db(0x06);
        a.sta(ADDR_FDC_SEC);
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);
        a.db(0x3E);
        a.db(0x07);                         // MVI A,7 - seed
        a.call("fill");
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);
        a.db(0x1E);
        a.db(0x01);                         // MVI E,1 - фаза записи
        a.db(0x3E);
        a.db(CMD_WR_DEL);
        a.call("rwcmd");                                // B = итоговый статус
        a.db(0x78);                                     // MOV A,B
        a.db(0xE6);
        a.db(MASK_WR_ERR);
        a.jz("td_ok");
        a.db(0x37);                                     // STC
        a.jmp("td_rep");
        a.label("td_ok");
        a.db(0xB7);                                     // ORA A - CY=0
        a.label("td_rep");
        a.call("report");                               // печатает B - реальный статус

        // --- TE: контрольное чтение удалённой записи после записи ---
        probeReadDeleted(a, "l_te", CMD_RD_DEL, 6, 7);

        // --- Завершение ---
        a.lxiDeRef("m_done");
        a.call("prints");
        a.db(0xC3);
        a.constAddr(0x0000);                // JMP 0 - выход через BDOS 0

        //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
        // Подпрограммы
        //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=

        // waitd: ждёт снятия busy, до 256*64К опросов. Задержка завершения многосекторной
        // цепочки - реальные ~200 мс оборота диска, а счётчик из команд CPU при полной
        // скорости эмуляции выгорает за миллисекунды, поэтому цикл двойной.
        a.label("waitd");
        a.db(0x01);
        a.constAddr(0x0000);                // LXI B,0 - внешний счётчик
        a.label("wd0");
        a.db(0x11);
        a.constAddr(0x0000);                // LXI D,0 - внутренний счётчик
        a.label("wd1");
        a.lda(ADDR_FDC_CMD);
        a.db(0xE6);
        a.db(0x01);                         // busy?
        a.db(0xC8);                                     // RZ
        a.db(0x1B);                                     // DCX D
        a.db(0x7A);                                     // MOV A,D
        a.db(0xB3);                                     // ORA E
        a.jnz("wd1");
        a.db(0x05);                                     // DCR B
        a.jnz("wd0");
        a.db(0xC9);

        // rwcmd: пускает команду (A) и обслуживает фазу данных; возвращает B = статус.
        // HL = буфер, BC = число байтов, E = направление (0 - чтение порт->буфер,
        // не 0 - запись буфер->порт); если DRQ не наступит (чистый RNF) - просто выход.
        a.label("rwcmd");
        a.sta(ADDR_FDC_CMD);
        a.label("rw1");
        a.lda(ADDR_FDC_CMD);
        a.db(0x57);                                     // MOV D,A
        a.db(0xE6);
        a.db(0x02);                         // DRQ?
        a.jnz("rw2");
        a.db(0x7A);                                     // MOV A,D
        a.db(0xE6);
        a.db(0x01);                         // busy?
        a.jz("rwend");
        a.jmp("rw1");
        a.label("rw2");
        a.db(0x7B);                                     // MOV A,E - направление обмена
        a.db(0xB7);                                     // ORA A
        a.jnz("rww");
        a.lda(ADDR_FDC_DAT);                            // чтение: порт -> буфер
        a.db(0x77);                                     // MOV M,A
        a.jmp("rwnext");
        a.label("rww");
        a.db(0x7E);                                     // запись: буфер -> порт
        a.sta(ADDR_FDC_DAT);
        a.label("rwnext");
        a.db(0x23);                                     // INX H
        a.db(0x0B);                                     // DCX B
        a.db(0x78);                                     // MOV A,B
        a.db(0xB1);                                     // ORA C
        a.jz("rwend");
        a.jmp("rw1");
        a.label("rwend");
        a.lda(ADDR_FDC_CMD);
        a.db(0xE6);
        a.db(0x01);
        a.jz("rw3");
        a.call("waitd");                                // busy держится - добить ожиданием
        a.label("rw3");
        a.lda(ADDR_FDC_CMD);
        a.db(0x47);                                     // MOV B,A
        a.db(0xC9);

        // vfy: сверяет BC байтов (HL) с рядом от E; CY=1 при первом расхождении.
        a.label("vfy");
        a.db(0x7B);                                     // MOV A,E
        a.db(0xBE);                                     // CMP M
        a.jz("vf2");
        a.db(0x3E);
        a.db(0x01);                         // MVI A,1
        a.db(0x37);                                     // STC
        a.db(0xC9);
        a.label("vf2");
        a.db(0x23);                                     // INX H
        a.db(0x1C);                                     // INR E
        a.db(0x0B);                                     // DCX B
        a.db(0x78);                                     // MOV A,B
        a.db(0xB1);                                     // ORA C
        a.jnz("vfy");
        a.db(0xAF);                                     // XRA A - CY=0
        a.db(0xC9);

        // fill: заполняет BC байтов (HL) рядом от E (вход: BC, HL, E=A)
        a.label("fill");
        a.db(0x5F);                                     // MOV E,A
        a.label("fl1");
        a.db(0x7B);                                     // MOV A,E
        a.db(0x77);                                     // MOV M,A
        a.db(0x23);                                     // INX H
        a.db(0x1C);                                     // INR E
        a.db(0x0B);                                     // DCX B
        a.db(0x78);
        a.db(0xB1);
        a.jnz("fl1");
        a.db(0xC9);

        // prints: печать строки с $ по DE
        a.label("prints");
        a.db(0xC5);
        a.db(0xD5);
        a.db(0xE5);
        a.db(0xF5); // PUSH B,D,H,PSW
        a.db(0x0E);
        a.db(0x09);                         // MVI C,9
        a.db(0xCD);
        a.constAddr(0x0005);                // CALL 5
        a.db(0xF1);
        a.db(0xE1);
        a.db(0xD1);
        a.db(0xC1); // POP PSW,H,D,B
        a.db(0xC9);

        // puth: печать A как двух hex-цифр
        a.label("puth");
        a.db(0xF5);                                     // PUSH PSW
        a.db(0x0F);
        a.db(0x0F);
        a.db(0x0F);
        a.db(0x0F); // RRC x4 - старшая тетрада
        a.db(0xE6);
        a.db(0x0F);
        a.call("ph1");
        a.db(0xF1);                                     // POP PSW
        a.db(0xE6);
        a.db(0x0F);                         // младшая тетрада, провал в ph1
        a.label("ph1");
        a.db(0xFE);
        a.db(0x0A);                         // CPI 10
        a.db(0xDA);
        a.refAddr("ph2");                   // JC
        a.db(0xC6);
        a.db(0x07);                         // ADI 7
        a.label("ph2");
        a.db(0xC6);
        a.db(0x30);                         // ADI '0'
        a.db(0x5F);                                     // MOV E,A
        a.db(0xC5);
        a.db(0xD5);
        a.db(0xE5);
        a.db(0xF5);
        a.db(0x0E);
        a.db(0x02);
        a.db(0xCD);
        a.constAddr(0x0005);
        a.db(0xF1);
        a.db(0xE1);
        a.db(0xD1);
        a.db(0xC1);
        a.db(0xC9);

        // report: печатает "ST=xx PASS/FAIL" по вердикту CY и статусу B
        a.label("report");
        a.db(0xC5);                                     // PUSH B
        a.db(0xF5);                                     // PUSH PSW (вердикт)
        a.lxiDeRef("m_st");
        a.call("prints");
        a.db(0xF1);                                     // POP PSW
        a.db(0xF5);                                     // PUSH PSW
        a.db(0x78);                                     // MOV A,B
        a.call("puth");
        a.db(0xF1);                                     // POP PSW
        a.db(0xDA);
        a.refAddr("rp_fail");               // JC
        a.lxiDeRef("m_pass");
        a.jmp("rp_go");
        a.label("rp_fail");
        a.lxiDeRef("m_fail");
        a.label("rp_go");
        a.call("prints");
        a.db(0xC1);                                     // POP B
        a.db(0xC9);

        // expectRnf: вердикт по B: бит 4 (RNF) должен быть взведён
        a.label("expectRnf");
        a.db(0x78);
        a.db(0xE6);
        a.db(0x10);
        a.jz("er_bad");
        a.db(0xAF);
        a.db(0xC9);
        a.label("er_bad");
        a.db(0x37);
        a.db(0xC9);

        // Данные
        a.label("statp");
        a.db(0x00);
        a.label("bufp");
        a.db(0x00, 0x00);

        // Строки ($-терминатор добавляет str: используем 0x24 отдельно)
        a.label("m_banner");
        a.str(S_BANNER);
        a.db(0x24);
        a.label("l_rst");
        a.str(S_RST);
        a.db(0x24);
        a.label("l_seek");
        a.str(S_SEEK);
        a.db(0x24);
        a.label("l_t1");
        a.str(S_T1);
        a.db(0x24);
        a.label("l_t2");
        a.str(S_T2);
        a.db(0x24);
        a.label("l_t3");
        a.str(S_T3);
        a.db(0x24);
        a.label("l_t4");
        a.str(S_T4);
        a.db(0x24);
        a.label("l_t5");
        a.str(S_T5);
        a.db(0x24);
        a.label("l_t6");
        a.str(S_T6);
        a.db(0x24);
        a.label("l_t7");
        a.str(S_T7);
        a.db(0x24);
        a.label("l_t8");
        a.str(S_T8);
        a.db(0x24);
        a.label("l_t9");
        a.str(S_T9);
        a.db(0x24);
        a.label("l_ta");
        a.str(S_TA);
        a.db(0x24);
        a.label("l_tb");
        a.str(S_TB);
        a.db(0x24);
        a.label("l_tc");
        a.str(S_TC);
        a.db(0x24);
        a.label("l_td");
        a.str(S_TD);
        a.db(0x24);
        a.label("l_te");
        a.str(S_TE);
        a.db(0x24);
        a.label("m_st");
        a.str(S_ST);
        a.db(0x24);
        a.label("m_pass");
        a.str(S_PASS);
        a.db(0x24);
        a.label("m_fail");
        a.str(S_FAIL);
        a.db(0x24);
        a.label("m_done");
        a.str(S_DONE);
        a.db(0x24);

        return a.image();
    }

    /**
     * Блок чтения с верификацией содержимого против эталонного ряда.
     * Перед вызовом физическая сторона уже установлена.
     */
    private static void probeRead(final @NotNull Asm a,
                                  final @NotNull String nameLabel,
                                  final int cmd,
                                  final int sector,
                                  final int seed) {
        // Метки локальны для копии блока: повторное определение в микроассемблере
        // затёрло бы предыдущее, и все переходы ушли бы в последнюю копию
        final String badLabel = "pr_bad_" + nameLabel.substring(2);
        final String repLabel = "pr_rep_" + nameLabel.substring(2);
        a.lxiDeRef(nameLabel);
        a.call("prints");
        a.db(0x3E);
        a.db(sector);
        a.sta(ADDR_FDC_SEC);
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);                // LXI B,1024
        a.db(0xAF);
        a.db(0x5F);                         // E=0 - фаза чтения
        a.db(0x3E);
        a.db(cmd);
        a.call("rwcmd");                                // B = статус
        a.lda(ADDR_FDC_CMD);
        a.staRef("statp");

        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);
        a.db(0x1E);
        a.db(seed);                         // MVI E,seed - vfy сверяет с рядом от E
        a.call("vfy");                                  // CY = ошибка сверки
        a.db(0x4F);                                     // MOV C,A - вердикт сверки (0/1)
        a.ldaRef("statp");
        a.db(0x47);                                     // MOV B,A
        a.db(0x78);                                     // MOV A,B
        a.db(0xE6);
        a.db(MASK_RD_ERR);
        a.jnz(badLabel);
        a.db(0x79);                                     // MOV A,C
        a.db(0xB7);                                     // ORA A
        a.jnz(badLabel);
        a.db(0xB7);                                     // ORA A - CY=0, статус в B сохранён
        a.jmp(repLabel);
        a.label(badLabel);
        a.db(0x37);
        a.label(repLabel);
        a.call("report");
    }

    /**
     * Блок чтения без верификации: успехом считается установленный RNF.
     */
    private static void probeReadNoVerify(final @NotNull Asm a,
                                          final @NotNull String nameLabel,
                                          final int cmd,
                                          final int sector) {
        a.lxiDeRef(nameLabel);
        a.call("prints");
        a.db(0x3E);
        a.db(sector);
        a.sta(ADDR_FDC_SEC);
        a.db(0x3E);
        a.db(cmd);
        a.call("rwcmd");
        a.call("expectRnf");
        a.call("report");
    }

    /**
     * Блок чтения реально существующей удалённой записи: успех - ошибки сброшены,
     * взведён бит Record Type (статус 0x20), данные сошлись с рядом от seed.
     */
    private static void probeReadDeleted(final @NotNull Asm a,
                                         final @NotNull String nameLabel,
                                         final int cmd,
                                         final int sector,
                                         final int seed) {
        final String badLabel = "pd_bad_" + nameLabel.substring(2);
        final String repLabel = "pd_rep_" + nameLabel.substring(2);
        a.lxiDeRef(nameLabel);
        a.call("prints");
        a.db(0x3E);
        a.db(sector);
        a.sta(ADDR_FDC_SEC);
        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);                // LXI B,1024
        a.db(0xAF);
        a.db(0x5F);                         // E=0 - фаза чтения
        a.db(0x3E);
        a.db(cmd);
        a.call("rwcmd");                                // B = статус
        a.lda(ADDR_FDC_CMD);
        a.staRef("statp");

        a.lhldRef("bufp");
        a.db(0x01);
        a.constAddr(0x0400);
        a.db(0x1E);
        a.db(seed);                         // MVI E,seed - vfy сверяет с рядом от E
        a.call("vfy");                                  // CY = ошибка сверки
        a.db(0x4F);                                     // MOV C,A - вердикт сверки (0/1)
        a.ldaRef("statp");                              // B уничтожен vfy - статус берём из ячейки
        a.db(0x47);                                     // MOV B,A - статус к печати
        a.db(0x78);                                     // MOV A,B
        a.db(0xE6);
        a.db(MASK_RD_ERR);
        a.db(0xFE);
        a.db(0b0010_0000);                  // CPI 0x20 - должен остаться только Record Type
        a.jnz(badLabel);
        a.db(0x79);                                     // MOV A,C
        a.db(0xB7);                                     // ORA A
        a.jnz(badLabel);
        a.db(0xB7);                                     // ORA A - CY=0, статус в B сохранён
        a.jmp(repLabel);
        a.label(badLabel);
        a.db(0x37);
        a.label(repLabel);
        a.call("report");
    }

    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=
    // Стенд
    //=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=

    private static void check(final boolean condition, final @NotNull String name) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.out.println("FAILED: " + name);
        }
    }

    private static final class TrackStream {
        private final ByteArrayOutputStream fOut = new ByteArrayOutputStream();

        void raw(final int value) {
            fOut.write(value);
        }

        void fill(final int value, final int count) {
            for (int i = 0; i < count; i++) {
                fOut.write(value);
            }
        }

        void sync() {
            fill(0x00, 12);
        }

        void header(final int c, final int h, final int r, final int n) {
            raw(0xF5);
            raw(0xF5);
            raw(0xF5);
            raw(0xFE);
            raw(c);
            raw(h);
            raw(r);
            raw(n);
            raw(0xF7);
        }

        void data(final int mark, final byte[] body) {
            raw(0xF5);
            raw(0xF5);
            raw(0xF5);
            raw(mark);
            fOut.write(body, 0, body.length);
            raw(0xF7);
        }

        byte[] toByteArray() {
            return fOut.toByteArray();
        }
    }

    /**
     * Единая формула содержимого сектора: совпадает с формулой пробника.
     */
    private static byte[] sectorBody(final int r, final int h, final int size) {
        final byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = (byte) ((i + r + (h << 6)) & 0xFF);
        }
        return body;
    }

    private static byte[] buildFormatterTrack(final int c,
                                              final int h,
                                              final int count,
                                              final int nCode,
                                              final int deletedSector) {

        final TrackStream ts = new TrackStream();
        ts.fill(0x4E, 80);
        ts.sync();
        ts.raw(0xF6);
        ts.raw(0xF6);
        ts.raw(0xF6);
        ts.raw(0xFC);
        ts.fill(0x4E, 50);
        final int size = 128 << (nCode & 0x03);
        for (int i = 0; i < count; i++) {
            final int r = i + 1;
            ts.sync();
            ts.header(c, h, r, nCode);
            ts.fill(0x4E, 22);
            ts.sync();
            ts.data(r == deletedSector ? 0xF8 : 0xFB, sectorBody(r, h, size));
            ts.fill(0x4E, 84);
        }
        return ts.toByteArray();
    }

    /**
     * Вся последовательность проверок пробника ВГ93: общая для main() и прогона под JUnit.
     *
     * @throws Exception если стенд не собрался или обмен не пошёл
     */
    private static void runChecks() throws Exception {
        final Path dir = Files.createTempDirectory("spmx_fdc_probe");

        // =-=-= Образ: дорожка 5 обеих сторон, секторы 1..5 по 1024;
        // на стороне 0 добавлен сектор 6 как реально удалённая запись (метка F8) =-=-=
        final File fdiFile = dir.resolve("probe.fdi").toFile();
        FloppyDiskImage.createBlankFdi(fdiFile);
        final FloppyDiskImage image = new FloppyDiskImage(fdiFile);
        final byte[] rawSide0 = buildFormatterTrack(5, 0, 6, 3, 6);
        final byte[] rawSide1 = buildFormatterTrack(5, 1, 5, 3, -1);
        image.replaceTrack(5, 0, FloppyDiskImage.parseMfmTrack(rawSide0, rawSide0.length));
        image.replaceTrack(5, 1, FloppyDiskImage.parseMfmTrack(rawSide1, rawSide1.length));
        image.saveIfDirty();

        // =-=-= Стенд: память + FDC + служебные порты + CPU =-=-=
        final MemoryManager memory = new MemoryManager();
        memory.addMemoryUnit(0x0000, new SimpleMemory(ADDR_FDC_CMD)); // 0x0000..0xFFE7
        final ClockSpeedGenerator gen = new ClockSpeedGenerator(ClockSpeedGenerator.CLOCK_SPEED);
        final FloppyDiskController fdc = new FloppyDiskController(null, gen);
        memory.addMemoryUnit(0xFFE8, fdc);
        memory.addMemoryUnit(0xFFF0, new FloppyDiskControllerPort(fdc, null));

        // Вставляем образ в дисковод A (закрытые поля - через reflection, как в других самопроверках проекта)
        final Field driveField = FloppyDiskController.class.getDeclaredField("fDriveA");
        driveField.setAccessible(true);
        final Object drive = driveField.get(fdc);
        final Method insert = drive.getClass().getDeclaredMethod("insertDisk", File.class);
        insert.setAccessible(true);
        insert.invoke(drive, fdiFile);

        final CpuCore cpu = new CpuI8080(null, memory, null);
        cpu.setActive(true);

        // ВРЕМЕННАЯ ДИАГНОСТИКА: прямое Java-чтение сектора 1 стороны 0 до запуска пробника -
        // отделяет корректность чтения эмулятором от ошибок в asm сверки
        if (Boolean.getBoolean("fdcprobe.javaread")) {
            try {
                memory.writeByte(ADDR_AUX_DRIVE, 0x00);
                memory.writeByte(ADDR_FDC_CMD, CMD_RESTORE);
                for (int i = 0; (i < 100_000) && ((memory.readByte(ADDR_FDC_CMD) & 0x01) != 0); i++) {
                    Thread.sleep(1L);
                }
                memory.writeByte(ADDR_FDC_TRK, 0x00);
                memory.writeByte(ADDR_FDC_DAT, 0x05);
                memory.writeByte(ADDR_FDC_CMD, CMD_SEEK);
                for (int i = 0; (i < 100_000) && ((memory.readByte(ADDR_FDC_CMD) & 0x01) != 0); i++) {
                    Thread.sleep(1L);
                }
                memory.writeByte(ADDR_AUX_SIDE, 0x00);
                memory.writeByte(ADDR_FDC_SEC, 0x01);
                memory.writeByte(ADDR_FDC_CMD, CMD_READ);
                final StringBuilder jr = new StringBuilder("[dbg] java-read:");
                boolean done = false;
                for (int i = 0; !done && (i < 4096); i++) {
                    for (int w = 0; w < 20_000; w++) {
                        final int st = memory.readByte(ADDR_FDC_CMD);
                        if ((st & 0x02) != 0) {
                            if (i < 8) {
                                jr.append(' ').append(String.format("%02X", memory.readByte(ADDR_FDC_DAT)));
                            }
                            break;
                        }
                        if ((st & 0x01) == 0) {
                            done = true;
                            break;
                        }
                    }
                }
                System.out.println(jr + " st=" + String.format("%02X", memory.readByte(ADDR_FDC_CMD)));
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }

        // Загрузка пробника на 0x0100; BDOS-заглушка RET на 5 и база BDOS по адресу 6
        final byte[] probe = buildProbe();
        final int start = 0x0100;
        cpu.setCommonRegPair(9, start); // PC = 0x0100
        memory.writeByte(5, 0xC9);   // RET
        memory.writeByte(6, 0xF0);   // база BDOS: 0xFDF0
        memory.writeByte(7, 0xFD);
        for (int i = 0; i < probe.length; i++) {
            memory.writeByte(i + start, probe[i] & 0xFF);
        }

        final StringBuilder out = new StringBuilder();
        long guard = 0;
        boolean exited = false;
        while (true) {
            while (!cpu.cycle()) {
                //
            }
            guard++;
            final int pc = cpu.getCommonRegPair(9);
            if (pc == 0) {
                exited = true;
                break;
            }
            if ((pc == 5) && callBdos(cpu, memory, out)) {
                break;
            }

            // Без этого замедления, данный тест сваливается в "Пробник завис"
            if (guard % 10000 == 0) {
                Thread.sleep(1L);
            }

            if (guard > 60_000_000L) {
                System.out.println("Пробник завис (лимит команд)");
                break;
            }
        }
        // Сравнение сырого вывода: и в бинаре, и в эталоне одни и те же \r\n
        final String actual = out.toString();

        // =-=-= Эталонный вывод - из тех же строк-имён, что ушли в бинарь =-=-=
        final String expected =
                S_BANNER
                        + S_RST + S_ST + "04" + S_PASS
                        + S_SEEK + S_ST + "00" + S_PASS
                        + S_T1 + S_ST + "00" + S_PASS
                        + S_T2 + S_ST + "00" + S_PASS
                        + S_T3 + S_ST + "10" + S_PASS
                        + S_T4 + S_ST + "00" + S_PASS
                        + S_T5 + S_ST + "10" + S_PASS
                        + S_T6 + S_ST + "00" + S_PASS
                        + S_T7 + S_ST + "00" + S_PASS
                        + S_T8 + S_ST + "10" + S_PASS
                        + S_T9 + S_ST + "00" + S_PASS
                        + S_TA + S_ST + "10" + S_PASS
                        + S_TB + S_ST + "20" + S_PASS
                        + S_TC + S_ST + "10" + S_PASS
                        + S_TD + S_ST + "00" + S_PASS
                        + S_TE + S_ST + "20" + S_PASS
                        + S_DONE;

        check(exited, "Пробник дошёл до выхода через BDOS 0");
        check(expected.equals(actual), "Вывод пробника совпал с эталоном");
        if (!expected.equals(actual)) {
            final String[] expLines = expected.split("\r\n");
            final String[] actLines = actual.split("\r\n");
            for (int i = 0; i < Math.max(expLines.length, actLines.length); i++) {
                final String exp = i < expLines.length ? expLines[i] : "<нет>";
                final String act = i < actLines.length ? actLines[i] : "<нет>";
                System.out.println((exp.equals(act) ? "  OK  " : "DIFF ")
                        + '[' + i + "] EXP='" + exp + "'  ACT='" + act + "'");
            }
        }

        // Выгружаем проверенный бинарь для живого запуска в эмуляторе
        try {
            final Path deliverable = Paths.get(".tmp/FDCPROBE.COM");
            if (deliverable.getParent() != null) {
                Files.createDirectories(deliverable.getParent());
            }
            Files.write(deliverable, probe);
            System.out.println("FDCPROBE.COM сохранён: " + deliverable.toAbsolutePath()
                    + " (" + probe.length + " байт)");
        } catch (final Exception e) {
            System.out.println("Не удалось сохранить FDCPROBE.COM: " + e);
        }

        System.out.printf("passed=%d failed=%d%n", passed, failed);

        // Поток ядра контроллера НГМД бесконечный и не демон - без его остановки
        // JVM самопроверки не завершится после успешного прогона
        for (final Thread t : Thread.getAllStackTraces().keySet()) {
            if ("FloppyDiskController".contentEquals(t.getName())) {
                t.interrupt();
            }
        }
    }

    /**
     * Точка входа: протокол приёмки в консоль и код возврата для запуска вручную.
     *
     * @param args не используются
     * @throws Exception если проверка не прошла
     */
    static void main(final String[] args) throws Exception {
        runChecks();
        if (failed > 0) {
            System.exit(1);
        }
    }

    /**
     * Прогон под JUnit: те же проверки, любая неудача даёт AssertionError.
     * Медленный: оборот диска ~200 мс на каждом конце цепочки, минуты на прогон.
     *
     * @throws Exception если проверка не прошла
     */
    @Test
    void selfChecksPass() throws Exception {
        runChecks();
        assertEquals(0, failed);
    }

    /**
     * Эмуляция BDOS: функции 0 (выход), 2 (символ), 9 (строка до $).
     */
    private static boolean callBdos(final @NotNull CpuCore cpu,
                                    final @NotNull MemoryManager memory,
                                    final @NotNull StringBuilder out) {
        final int c = cpu.getCommonRegPair(0) & 0xFF;
        final int de = cpu.getCommonRegPair(2);
        switch (c) {
            case 0:
                return true;
            case 2:
                out.append((char) (de & 0xFF));
                break;
            case 9: {
                int adr = de & 0xFFFF;
                int value;
                do {
                    value = memory.readByte(adr++) & 0xFF;
                    if (value != 0x24) {
                        out.append((char) value);
                    }
                }
                while (value != 0x24);
                break;
            }
            default:
                break;
        }
        return false;
    }
}
