; ============================================================================
; Sinclair V3.03  *AVSh* 1995/2026
; Работа с дисками ZX Spectrum (TR-DOS) на "Специалисте MX": процессор i8080,
; контроллер НГМД КР1818ВГ93 (порты FFE8..FFEB, доп. порты FFF0/FFF2).
; Исходники утеряны; файл получен дизассемблированием оригинального
; бинарника Sinclair_v3.02.i80 (код с адреса 0DD00). Комментарии
; восстановлены по коду, 2026-12-07; версия поднята до 3.03 (правки ниже),
; парные файлы - Sinclair_v3.03.i80/.cpu.
;
; Структура диска TR-DOS (дорожка 0):
;   физ.секторы R1..R8  - каталог, копия в 0D400..0DBFF (страница = сектор-3),
;   физ.сектор  R9      - служебный сектор, копия в 0DC00..0DCFF;
;   логический сектор N соответствует физическому R = N+1 (нумерация с 1).
; Запись каталога (16 байт):
;   +0..7  имя (байт +0: 00 - запись свободна, 01 - удалена)
;   +8     тип ('B','C','D','#')
;   +9,10  параметр 1 (для 'C' - начальный адрес)
;   +11,12 параметр 2 (длина файла)
;   +13    длина в секторах
;   +14    первый логический сектор
;   +15    первая логическая дорожка
; Служебный сектор:
;   +225/+226 первый свободный сектор/дорожка, +227 тип диска (16h = 80/2),
;   +228 файлов, +229/+230 свободных секторов (LE), +231 ид. 10h,
;   +244 удаленных файлов, +245..252 метка диска.
;
; ИСПРАВЛЕНИЯ 2026-12-07 относительно оригинала:
;  1) WRSECT: после цикла записи сектора добавлено ожидание снятия BUSY
;     (CALL WAITRDY). ВГ93 после последнего байта данных еще дописывает CRC и
;     остается BUSY; очередная команда (в WRCAT это запись системного сектора,
;     фиксирующего занятое место) подавалась в этот хвост и молча терялась.
;     Каталог обновлялся, указатель свободного места - нет: второй файл
;     попадал на место первого, а после JMP RDCAT каталог и система заново
;     читались с диска, закрепляя старое положение.
;  2) RESTFAIL: правка 2026-12-07 ОТМЕНЕНА 2026-12-14. Проверка после RESTORE
;     читает бит 40h регистра статуса - это WRITE PROTECT, а не итог RESTORE
;     (дорожка 0 - бит 04h, его сверяет RESEEK); текст автора возвращен.
;  3) Счетчик файлов в служебном секторе (+228) ведется как у TR-DOS -
;     общее число записей каталога, включая удаленные. Раньше при удалении
;     он декрементировался (при "оживлении" записи переименованием -
;     инкрементировался), и после цепочки "удалить - записать" новый файл
;     ложился в каталог за границей счетчика: настоящая TR-DOS машина
;     такой файл не видела.
; ============================================================================
          ORG   0DD00h

          LDA   pE1
          ANI   02h
          CZ    ABOUT ;заставка об авторе при первом включении

; --- Проверка диска: дважды READ ADDRESS (0C4h), стороны 0 и 1 ---
; Код длины записи в ответе должен быть 01h (256 байт) - иначе это не
; TR-DOS диск; ошибка чтения второй стороны - не DS/DD.
DSKCHK:   XRA   A
          STA   q0D
          MVI   A,1Fh
          CALL  C0F
          LXI   H,s02
          CALL  C18
          LXI   H,b01 ;0E3A3h
          CALL  C18
          LXI   H,s03
          CALL  C18
          CALL  C03
          CPI   1Bh
          JZ    T00
          LXI   H,b01 ;0E3A3h
          CALL  C18
          LDA   pE8
          ANI   80h
          JZ    DSKGO
          LXI   H,s15
          CALL  C18
          JMP   MSGWAIT

DSKGO:    XRA   A
          STA   pF2
          STA   pE8
          CALL  WAITBSY
          CALL  WAITRDY
          LXI   H,d18   ;0D400h
          MVI   D,02h
HDLOOP:   LXI   B,pEB
          MVI   A,0C4h  ;READ ADDRESS
          MVI   E,06h   ;ответ ВГ93 - 6 байтов (цил/стор/сект/длина/CRC)
          STA   pE8
HDWAIT:   LDA   pE8
          RRC
          JNC   HDWAIT  ;ждать BUSY
HDBYTS:   STA   pF0
          LDAX  B       ;байт из pEB, темп задает HOLD (pF0)
          MOV   M,A
          INX   H
          DCR   E
          JNZ   HDBYTS
          XRA   A
          STA   pF2     ;снова сторона 0
          CALL  WAITRDY ;дождаться конца команды
          LDA   pE8
          ANI   18h     ;ошибка чтения?
          JNZ   HDERR
          DCR   D
          JZ    HDCKLEN
          MVI   A,0FFh  ;и вторая сторона
          STA   pF2
          JMP   HDLOOP

HDCKLEN:  LDA   d19 ;0D403h
          CPI   01h ;код длины = 256 байт?
          JZ    RDCAT
          LXI   H,s00
          JMP   SHOWMSG

HDERR:    LXI   H,s01
SHOWMSG:  CALL  C18
MSGWAIT:  CALL  C03
          JMP   DSKCHK

s00:      DB    ' Не  TR-DOS  диск !!! ',00h
s01:      DB    ' Не  > DS/DD <  !!! ',00h
; --- Перечитать с диска каталог R1..R8 и служебный R9 -> 0D400..0DCFF ---
RDCAT:    MVI   A,01h
          STA   pEA   ;первый читаемый физ.сектор R1
          LXI   H,d18 ;0D400h
          MVI   A,09h ;9 секторов подряд
RDCATLP:  CALL  RDMULT
          JNZ   CATERR
DRAWSCR:  MVI   A,1Fh
          CALL  C0F
          CALL  INFOPNL
          LXI   H,d0A ;9022h
          MVI   C,30h
          MVI   A,0FFh
FRM1:     MOV   M,A
          INR   L
          MOV   M,A
          DCR   L
          INR   H
          DCR   C
          JNZ   FRM1
          LXI   H,d0B ;9033h
          MVI   C,2Ah
FRM2:     MOV   A,M
          ORI   0C0h
          MOV   M,A
          DCR   L
          DCR   C
          JNZ   FRM2
          LXI   H,d15 ;0BF23h
FRM3:     MOV   A,M
          ORI   03h
          MOV   M,A
          DCR   L
          JNZ   FRM3
          LXI   H,d11 ;9A33h
          MVI   C,11h
FRM4:     MOV   A,M
          ORI   0Ch
          MOV   M,A
          DCR   L
          DCR   C
          JNZ   FRM4
          LXI   H,d0C ;9034h
          MVI   A,0FFh
          MVI   C,0Ah
FRM5:     MOV   M,A
          INR   L
          MOV   M,A
          DCR   L
          INR   H
          DCR   C
          JNZ   FRM5
          MVI   M,0FCh
          INR   L
          MVI   M,0FCh
          LXI   H,s04
          CALL  C18
          CALL  LSINIT
PROMPT:   LXI   H,b01 ;0E3A3h
          CALL  C18
          LXI   H,s05
          CALL  C18
          CALL  REDRLIN
KEYDSP:   CALL  C03   ;ожидание клавиши
          CPI   19h   ;стрелка вверх
          JZ    KEYUP
          CPI   1Ah   ;стрелка вниз
          JZ    KEYDN
          ORA   A     ;F1-копировать на RAM-диск
          JZ    CP2RAM
          CPI   01h   ;F2-удалить
          JZ    DELFILE
          CPI   02h   ;F3-сменить/проверить диск
          JZ    DSKCHK
          CPI   03h   ;F4-сохранить на ZX-диск
          JZ    SAVEZX
          CPI   04h   ;F5-переименовать
          JZ    RENAME
          CPI   1Bh   ;ESC-выход
          JZ    EXITESC
          CPI   0Dh   ;ВК-карточка файла
          JZ    ONENTER
          JMP   KEYDSP

KEYUP:    CALL  CRDOFF
          CALL  UPDRAW
          CALL  REDRLIN
          JMP   KEYDSP

KEYDN:    CALL  CRDOFF
          LXI   H,d04 ;1701h
          CALL  C3C
          MVI   C,20h
          CALL  C09
          CALL  DNDRAW
          CALL  REDRLIN
          JMP   KEYDSP

EXITESC:  XRA   A
          STA   pE8
          JMP   T00

s02:      DB    8Ah,8Fh,'Sinclair_ V3.03 ',8Ah,' *AVSh* ',8Ah,' 2026 ',8Ah,00h
s03:      DB    ' Вставте  TR-DOS  диск (только DS/DD) ',00h
s04:      DB    1Bh,59h,24h,2Fh,1Dh,'Файл',0Fh,'  тип',0Fh,' старт',0Fh
          DB    ' объем',0Fh,' секторов',0Fh,0Ah,0Ah,00h
s05:      DB    8Ah,'  F1-Copy(',0Eh,'Ram) F2-Del F3-Disk F4-Save(',0Eh
          DB    'Disk) F5-Ren ESC-Quit',8Ah,00h
s06:      DB    8Ah,'          Копирование файла ',0Eh,8Ah,20h,00h
s07:      DB    20h,8Ah,1Dh,' в Ram-disk',8Ah,00h
s08:      DB    8Ah,'               Удалить файл ',0Eh,8Ah,20h,00h
s09:      DB    20h,8Ah,1Dh,' (Y/N)',8Ah,00h
q00:      DB    00h
s0A:      DB    1Dh,'G.f.(BK)',00h
s0B:      DB    '         ',00h
ONENTER:  LDA   q00
          ORA   A
          JNZ   FILECRD
          JMP   PROMPT

CRDOFF:   LDA   q00
          ORA   A
          RZ
          LHLD  q08
          MVI   L,36h
          CALL  C3C
          LXI   H,s0B
          CALL  C18
          XRA   A
          STA   q00
          RET

REDRLIN:  LXI   H,d00 ;0402h
          CALL  C3C
          CALL  ROWADR
          CALL  PRTNAME
          MVI   A,20h
          CALL  C0F
          MOV   A,M
          CALL  C0F
          INX   H
          INX   H
          INX   H
          MOV   A,M
          ORA   A     ;параметр2, младший = 0?
          JNZ   LREND
          INX   H
          MOV   A,M
          CPI   1Bh   ;параметр2, старший = 1Bh: длина 6912 = 0x1B00 -
          JNZ   LREND ;стандартный экранный файл Спектрума (SCREEN$)
          STA   q00
          LHLD  q08
          MVI   L,36h
          CALL  C3C
          LXI   H,s0A ;метка "G.f.(BK)" - графический файл
          CALL  C18
LREND:    LXI   H,d04 ;1701h
          CALL  C3C
          MVI   C,0Fh
          CALL  C09
          RET

DELFILE:  CALL  ROWADR
          MOV   A,M
          CPI   01h
          JZ    PROMPT
          PUSH  H
          LXI   H,b01 ;0E3A3h
          CALL  C18
          LXI   H,s08
          CALL  C18
          POP   H
          PUSH  H
          CALL  PRTNAME
          LXI   H,s09
          CALL  C18
          POP   H
          CALL  C03
          CPI   59h
          JZ    DELMARK
          JMP   PROMPT

DELMARK:  MVI   M,01h
          MOV   B,H
          LXI   H,d21 ;0DCF4h
          INR   M
WBACK:    CALL  WRCAT
          JMP   RDCAT

PRTNAME:  XRA   A
          STA   q01
          MVI   B,08h
          MOV   A,M
          CPI   01h
          JZ    DELCOL
PNLOOP:   MOV   A,M
          CALL  C0F
PNREST:   INX   H
          DCR   B
          JNZ   PNLOOP
          MVI   A,20h
          CALL  C0F
          LDA   q01
          ORA   A
          CNZ   COLRST
          RET

DELCOL:   MVI   A,0C1h
          STA   pF8
          MVI   C,8Ah
          CALL  C09
          MVI   A,0Eh
          CALL  C0F
          STA   q01
          JMP   PNREST

COLRST:   CALL  C09
          MVI   A,0B1h
          STA   pF8
          RET

q01:      DB    00h
; номер строки курсора q09 -> адрес записи каталога: HL = 0D400 + 16*q09
ROWADR:   LDA   q09
ROWCALC:  MVI   H,0D4h
          RRC
          RRC
          RRC
          RRC
          MOV   B,A
          ANI   0F0h
          MOV   L,A
          MOV   A,B
          ANI   0Fh
          ADD   H
          MOV   H,A
          RET

; --- F1: копировать файл с ZX-диска на RAM-диск ---
; Файл читается RDLOAD-ом в память с адреса 0000, затем ОС сохраняет его
; на RAM-диск (T48/T3F), а T42 прописывает файлу настоящий начальный адрес
; из записи каталога. Известная беда (readme): на ПУСТОЙ RAM-диск не
; копирует - сбой внутри функций ОС RAM-диска (страница FF), не здесь.
CP2RAM:   LXI   H,b01   ;0E3A3h
          CALL  C18
          LXI   H,s06
          CALL  C18
          CALL  ROWADR
          SHLD  q02
          CALL  PRTNAME
          LXI   H,s07
          CALL  C18
          LHLD  q02
          LXI   D,r0D   ;+13 записи
          DAD   D
          MOV   B,M     ;B = длина файла в секторах
          INX   H
          MOV   C,M     ;C = первый логический сектор
          INX   H
          MOV   A,M     ;A = первая дорожка (цил*2+сторона)
          CALL  RDLOAD  ;читаем весь файл в память с 0000
          MVI   A,0Ch
          LXI   H,b00   ;0E168h
CLRBUF:   MVI   M,20h
          INX   H
          DCR   A
          JNZ   CLRBUF
          MVI   C,08h
          LHLD  q02
          LXI   D,b00   ;0E168h
CPNAME:   MOV   A,M     ;имя (8 символов) -> b00
          STAX  D
          INX   H
          INX   D
          DCR   C
          JNZ   CPNAME
          INX   D
          MOV   A,M     ;тип файла -> b00
          STAX  D
          CPI   42h     ;'B' - BASIC?
          INX   H
          INX   H
          INX   H       ;HL = +11 записи (параметр 2)
          MOV   E,M
          INX   H
          JZ    BASICTY
          MOV   D,M     ;DE = длина файла
RMSAVE:   DCX   D       ;конечный адрес блока (файл лег от 0000)
          LXI   H,b00   ;0E168h
          CALL  T48     ;установить имя для ОС
          LXI   H,r00
          CALL  T3F     ;сохранить блок 0000..DE на RAM-диск
          JC    RAMFULL ;Диск мал
          LHLD  q02
          LXI   B,r0A
          DAD   B       ;+10/+11 записи = параметр 1
          MOV   D,M
          DCX   H
          MOV   E,M
          XCHG          ;HL = параметр 1 (стартовый адрес для 'C')
          CALL  T42     ;прописать файлу настоящий начальный адрес
          JMP   PROMPT

RAMFULL:  LXI   H,b01 ;0E3A3h
          CALL  C18
          LXI   H,s0C
          CALL  C18
          CALL  C03
          JMP   PROMPT

s0C:      DB    8Ah,'   Мал   RAM-диск',8Ah,00h
BASICTY:  INX   H ;для 'B': длина блока из одиночного байта +12
          LXI   D,r00
          MOV   D,M
          JMP   RMSAVE

; Буфер для T48 (сохранение на RAM-диск): сюда кладутся имя и тип файла
b00:      DB    78h,1Eh,20h,7Dh,1Fh,83h,8Fh,0C0h,47h,0E1h,1Fh,0FFh
q02:      DW    v01 ;0FF88h
CATERR:   MOV   C,A
          PUSH  D
          MVI   D,00h
          LDA   q04
          CALL  IOERRDLG
          POP   D
          ANA   A
          JZ    CATRETRY
          CPI   01h
          JZ    CATNEXT
          JMP   DSKCHK

CATRETRY: MOV   A,C
          JMP   RDCATLP

CATNEXT:  INR   H
          LDA   pEA
          INR   A
          STA   pEA
          MOV   A,C
          DCR   A
          JZ    DRAWSCR
          JMP   RDCATLP

; --- Панель информации о диске ---
INFOPNL:  PUSH  H
          LXI   H,s0D
          CALL  C18
          LXI   H,d22 ;0DCF5h
          CALL  C18
          LXI   H,s0E
          CALL  C18
          LDA   d1D   ;0DCE3h
          CPI   16h   ;тип диска: 16h = 80 дорожек
          JZ    TYPE80
          LXI   H,s13
TYPE40:   CALL  C18
          JMP   INFVALS

TYPE80:   LXI   H,s12
          JMP   TYPE40

INFVALS:  LXI   H,s0F
          CALL  C18
          LDA   d1E ;0DCE4h
          CALL  C15
          LXI   H,s10
          CALL  C18
          LDA   d21 ;0DCF4h
          CALL  C15
          LXI   H,s11
          CALL  C18
          LDA   d20 ;0DCE6h
          CALL  C15
          LDA   d1F ;0DCE5h
          CALL  C15
          POP   H
          RET

s0D:      DB    1Bh,59h,21h,2Bh,'Имя диска',0Eh,20h,00h
s0E:      DB    1Bh,59h,21h,45h,'Тип диска',0Eh,20h,00h
s0F:      DB    1Bh,59h,22h,22h,'Файлов',0Eh,20h,00h
s10:      DB    1Bh,59h,22h,2Fh,'Удаленных файлов',0Eh,20h,00h
s11:      DB    1Bh,59h,22h,45h,'Свободных секторов',0Eh,20h,00h
s12:      DB    '80/2',00h
s13:      DB    '40/2',00h
; --- Подача команды Type I ВГ93 через pE8: RESTORE/SEEK/STEP ---
; A < 50h - номер цилиндра для SEEK (максимум 79 = 4Fh, отсюда порог);
; контроллер готов? (нет - "Нет дискеты"), до 3 попыток при ошибке
; позиционирования; окончательный отказ - s14 ("Неисправность дисковода")
; или s16 ("Ошибка позиционирования").
FDCCMD:   PUSH  H
          PUSH  B
          PUSH  D
          LXI   D,pE8
          MVI   B,03h
          MOV   C,A
          CPI   50h
          JNC   SETMODE ;STEP-команды - без перестановки дорожки
          LDAX  D
          ANI   82h     ;NotReady / занят?
          JNZ   NODISK  ;"Нет дискеты"
SEEKCMD:  MOV   A,C
          STA   pEB     ;номер цилиндра для SEEK
          LDA   q03
          ORI   14h     ;сборка команды: шаг+загрузка головки
SEEKGO:   STAX  D       ;подать команду
          CALL  WAITBSY ;ждать начала исполнения
          CALL  WAITRDY ;ждать конца
          LDAX  D
          ANI   10h     ;SeekError?
          JNZ   RESEEK
          JMP   FDCOK

SETMODE:  CPI   53h ;разбор кода шаговой команды
          JC    DOSTEP
          ANI   03h ;младшие биты - режим шага
          STA   q03
          JMP   FDCOK

DOSTEP:   MOV   A,C
          CPI   51h
          JZ    STEPNOV
          LDA   q03
          ORI   54h ;шаг с обновлением регистра дорожки
          JMP   SEEKGO

STEPNOV:  LDA   q03
          ORI   74h ;шаг без обновления
          JMP   SEEKGO

DRVFAIL:  LXI   H,s14
          JMP   ERRPRT

NODISK:   LXI   H,s15
          JMP   ERRPRT

SEEKERR:  LXI   H,s16
ERRPRT:   CALL  C18
          MVI   A,0FFh
          JMP   FDCEXIT

s14:      DB    8Ah,90h,8Ah,'Неисправность дисковода',00h
s15:      DB    8Ah,90h,8Ah,'Нет дискеты',00h
s16:      DB    8Ah,90h,8Ah,'Ошибка позиционирования',00h
q03:      DB    01h
FDCOK:    XRA   A ;успех
FDCEXIT:  POP   D
          POP   B
          POP   H
          RET

RESEEK:   XRA   A       ;RESTORE для повторной попытки
          STAX  D
          CALL  WAITBSY
          CALL  WAITRDY
          CALL  RETRYDL ;пауза
          LDAX  D
          ANI   04h     ;дорожка 0 достигнута?
          JZ    DRVFAIL ;нет-"Неисправность дисковода"
          DCR   B
          JZ    SEEKERR ;попытки исчерпаны - "Ошибка позиционирования"
          JMP   SEEKCMD

; ждать снятия BUSY (команда ВГ93 завершена), портит только A
WAITRDY:  LDA   pE8
          RRC
          JC    WAITRDY
          RET

; задержка между попытками позиционирования
RETRYDL:  PUSH  H
          LXI   H,d08 ;3000h
DELAY:    DCX   H
          MOV   A,L
          ORA   H
          JNZ   DELAY
          POP   H
          RET

; ждать установки BUSY (команда принята), портит только A
WAITBSY:  LDA   pE8
          RRC
          JNC   WAITBSY
          RET

q04:      DB    02h
IOERRDLG: PUSH  B
          PUSH  H
          PUSH  PSW
          LXI   H,b01 ;0E3A3h
          CALL  C18
          POP   PSW
          ANI   10h
          JNZ   BADDISK
          LXI   H,s17
ERRPOS:   CALL  C18
          LDA   pE9
          CALL  C15
          MVI   A,0Eh
          CALL  C0F
          MOV   A,D
          ANI   01h
          CALL  C15
          MVI   A,0Eh
          CALL  C0F
          LDA   pEA
          CALL  C15
          LXI   H,s18
          CALL  C18
ERRLP:    CALL  C03
          MOV   B,A
          CPI   52h
          MVI   A,00h
          JZ    ERRRET
          MOV   A,B
          CPI   49h
          MVI   A,01h
          JZ    ERRRET
          MOV   A,B
          CPI   51h
          MVI   A,02h
          JZ    ERRRET
          JMP   ERRLP

BADDISK:  LXI   H,s19
          JMP   ERRPOS

ERRRET:   POP   H
          POP   B
          RET

b01:      DB    8Ah,90h,8Ah,00h
s17:      DB    'Ошибка чтения: ',00h
s18:      DB    0Eh,' R(повтор),I(игнор.),Q(выход)',00h
s19:      DB    'Плохой диск: ',00h
; --- Чтение файла с ZX-диска в память с адреса 0000 ---
; Вход: B = длина в секторах (+13), C = первый логический сектор (0..15),
; A = дорожка (цил*2+сторона). Цилиндр и сторона разделяются через RAR:
; нечетная дорожка - сторона 1. Продолжение на следующей дорожке - через
; смену стороны (CMA) или шаг внутрь (50h); на дорожке не более 16 секторов.
RDLOAD:   PUSH  D
          PUSH  H
          STC
          CMC          ;CY=0
          INR   C      ;C = физ.номер первого сектора R = S+1
          LXI   H,r00  ;приемник - с адреса 0000
          RAR          ;CY = бит стороны, A = цилиндр
          MVI   D,0FFh
          JC    RDSEEK ;сторона 1
          MVI   D,00h  ;сторона 0
RDSEEK:   CALL  FDCCMD
          ANA   A
          JNZ   RDFAIL
          MOV   A,C
          STA   pEA    ;регистр сектора = первый физ.сектор
          MOV   A,D
          STA   pF2    ;сторона
          MVI   A,11h
          SUB   C
          CMP   B      ;до конца дорожки или сколько осталось?
          JC    TRKCAP
          MOV   A,B
TRKCAP:   MOV   E,A    ;E = секторов в этом заходе
CHUNKRD:  CALL  RDMULT
          JNZ   RDERR
NEXTTRK:  MOV   A,B
          SUB   E
          MOV   B,A    ;осталось прочитать
          JZ    RDDONE
          MOV   C,A
          MVI   A,01h
          STA   pEA    ;на новой дорожке - снова с первого сектора
          MOV   A,D
          CMA          ;сменить сторону (FF<->00)
          MOV   D,A
          STA   pF2
          ANA   A
          JNZ   CAP16  ;была сторона 1 - цилиндр уже верный
          MVI   A,50h
          CALL  FDCCMD ;шаг внутрь на следующий цилиндр
          ANA   A
          JNZ   RDFAIL
CAP16:    MOV   A,C
          CPI   11h    ;на дорожке не больше 16 секторов
          JC    TRKCAP
          MVI   A,10h
          JMP   TRKCAP

RDERR:    MOV   C,A
          LDA   q04
          CALL  IOERRDLG ;диалог ошибки: повтор / игнор / выход
          ANA   A
          JZ    RDDREPT
          CPI   01h
          JZ    RSKIP
RDABORT:  XRA   A
          STA   pF2      ;отмена: вернуть сторону 0; третий POP снимает адрес
          POP   H        ;возврата из CALL RDLOAD - выход в меню без RET
          POP   H
          POP   H
          JMP   PROMPT

RDDREPT:  MOV   A,C
          JMP   CHUNKRD ;повтор того же захода

RSKIP:    LDA   pEA
          INR   A
          STA   pEA ;"игнор": перескочить плохой сектор
          INR   H
          MOV   A,C
          DCR   A
          JZ    NEXTTRK
          JMP   CHUNKRD

RDFAIL:   CALL  C03
          JMP   RDABORT

RDDONE:   XRA   A
          STA   pF2 ;готово: сторона 0 и выйти
          POP   H
          POP   D
          RET

; --- Мультичтение: прочитать E секторов подряд c (HL), команда 94h ------
; Темп - через HOLD (pF0); после каждого сектора проверка ошибок (18h);
; конец - Force Interrupt (D8h) и ожидание снятия BUSY.
; Возврат: Z - успех (A=0), NZ - код ошибки из статуса ВГ93.
RDMULT:   PUSH  B
          PUSH  D
          MOV   E,A
          MVI   D,00h
          LXI   B,pEB
          MVI   A,94h   ;READ MULTIPLE SECTOR
          STA   pE8
RMWAIT:   LDA   pE8
          RRC
          JNC   RMWAIT  ;ждать BUSY
RMBYTS:   STA   pF0
          LDAX  B       ;байт из pEB (темп - HOLD)
          MOV   M,A
          INX   H
          DCR   D
          JNZ   RMBYTS
          MVI   A,0Fh
RMPAUSE:  DCR   A
          JNZ   RMPAUSE
          LDA   pE8
          ANI   18h     ;ошибка чтения?
          JNZ   RMERR
          DCR   E
          JNZ   RMBYTS
RMFI:     MVI   A,0D8h
          STA   pE8     ;Force Interrupt
RMFINWT:  LDA   pE8
          RRC
          JC    RMFINWT ;ждать снятия BUSY
          MOV   A,E
          POP   D
          POP   B
          RET

RMERR:    STA   q04
          PUSH  PSW
          DCR   H
          POP   PSW
          JMP   RMFI

s1A:      DB    '\\\'
; --- F4: сохранить файл с RAM-диска на ZX-диск (TR-DOS) ---
; Диалог T24 дает границы блока: HL = начальный адрес (обязан быть 0000 -
; данные пишутся блоком от 0000), DE = конечный адрес. Длина = конец+1;
; проверка свободного места (d1F/d20); свободная запись каталога ищется
; сканированием с начала (как у BDOS); дескриптор собирается в MKDESC,
; данные пишет WRDATA, обновление каталога и системного сектора - WRCAT.
SAVEZX:   XRA   A
          STA   pE8      ;RESTORE
          CALL  WAITBSY
          CALL  WAITRDY
          LDA   pE8
          ANI   40h      ;защита от записи?
          JNZ   RESTFAIL
          LXI   H,s1A
          CALL  T2D
          CALL  T24      ;диалог: Z - отказ; HL = старт, DE = конец
          JZ    DRAWSCR
          MOV   A,L
          ORA   H
          JNZ   ERRSTRT  ;старт <> 0000 - отказ
          XCHG
          INX   H
          XCHG           ;DE = конец+1 (длина при старте 0000)
          MOV   C,D
          MOV   A,E
          ORA   A
          JZ    SPCHK
          INR   C        ;C = число 256-байтных секторов (с округлением вверх)
SPCHK:    LHLD  d1F      ;0DCE5h
          MOV   A,H
          ORA   A
          JNZ   FNDENT   ;свободных больше 255 - хватит
          MOV   A,L
          CMP   C
          JC    ERRSPACE ;свободных меньше нужного - "Мал TR-DOS диск"
FNDENT:   PUSH  B
          XRA   A        ;ищем запись с первым байтом 00 (свободную)
          LXI   H,d18    ;0D400h
          LXI   B,r10    ;шаг - 16 байт
FNDLP:    CMP   M
          JZ    MKDESC
          DAD   B
          JMP   FNDLP

MKDESC:   POP   B
          MOV   A,H
          CPI   0DCh    ;дошли до служебной страницы - свободных записей нет
          JZ    ERRSPACE
          CALL  T45     ;Имя последнего файла (HL буф)
          CALL  FINDRAM ;костыль: узнаем начальный адрес файла на RAM-диске -> q07
          MVI   A,08h
          ADD   L
          MOV   L,A     ;HL = запись+8: строим дескриптор
          MVI   M,43h   ;+8  тип 'C'
          INX   H
          LDA   q07
          MOV   M,A     ;+9 начальный адрес (из заголовка файла на RAM-диске)
          INX   H
          LDA   q07+1h
          MOV   M,A     ;+10
          INX   H
          MOV   M,E     ;+11 конец+1, младший
          INX   H
          MOV   M,D     ;+12 конец+1, старший
          INX   H
          MOV   M,C     ;+13 длина в секторах
          INX   H
          LDA   d1B     ;0DCE1h
          MOV   M,A     ;+14 первый логический сектор
          MOV   E,A
          INX   H
          LDA   d1C     ;0DCE2h
          MOV   M,A     ;+15 первая дорожка (цил*2+сторона)
          MOV   D,A
          MOV   B,H     ;B = страница каталога с этой записью
          MOV   A,C
          CALL  ADVPTR  ;сдвинуть указатель свободного места на C секторов
          LXI   H,d1E   ;0DCE4h
          INR   M       ;файлов +1
          INX   H
          MOV   A,M
          SUB   C       ;свободных секторов -C
          MOV   M,A
          INX   H
          JNC   WRFILE
          DCR   M       ;заем в старший байт
WRFILE:   PUSH  B
          MOV   B,C
          MOV   C,E
          MOV   A,D
          CALL  WRDATA  ;записать данные файла (от 0000, C секторов)
          POP   B
          CALL  WRCAT   ;записать страницу каталога и системный сектор
          JMP   RDCAT   ;перечитать все с диска и показать

ERRSTRT:  LXI   H,b01 ;0E3A3h
          CALL  C18
          LXI   H,s1B
          CALL  C18
          CALL  C03
          JMP   SAVEZX

ERRSPACE: LXI   H,b01 ;0E3A3h
          CALL  C18
          LXI   H,s1C
MSGPAUSE: CALL  C18
          CALL  C03
          JMP   DRAWSCR

RESTFAIL:LXI  H,b01 ;0E3A3h
	     CALL C18
	     LXI  H,s1D ;проверка читает бит 40h = защита от записи
	     JMP  MSGPAUSE

s1B:      DB    ' Не COPY 0000h !',00h
s1C:      DB    ' Мал TR-DOS диск !',00h
s1D:      DB    ' Защита записи !',00h
; --- Поиск файла на RAM-диске и чтение его начального адреса ---
; Костыль по замыслу автора: ОС начальный адрес файла на RAM-диске штатно
; не возвращает. Сканируем страницы RAM-диска (номер страницы берется из
; d17, биты D0-D2, подставляется в команды T36 самоизменением): заголовок
; ищем по совпадению 12 байтов с +3 заголовка с первыми 12 байтами записи
; каталога (имя+тип+параметр1); в найденном заголовке байты +24/+25 -
; начальный адрес -> q07.
FINDRAM:  PUSH  B
          PUSH  D
          XCHG      ;DE = указатель на сравниваемые байты записи
          LDA   d17 ;0D245h - служебная ячейка
          ANI   03h ;Фильтруем номер страницы RAM-диска
          STA   FRSIG+1h
          STA   q05+1h
          STA   q06+1h
          LXI   H,r03
FRSCAN:   PUSH  D
          PUSH  H
          MVI   B,0Ch
FRSIG:    MVI   A,00h
          CALL  T36
          LDAX  D
          CMP   C
          JNZ   FRNEXT
          INX   H
          INX   D
          DCR   B
          JNZ   FRSIG
          LXI   B,r09
          DAD   B
q05:      MVI   A,00h
          CALL  T36
          MOV   E,C
          INX   H
          CALL  T36
          MOV   D,C
          XCHG
          SHLD  q07
          POP   H
          POP   H
          POP   D
          POP   B
          RET

FRNEXT:   POP   H
          LXI   B,r15
          DAD   B
q06:      MVI   A,00h
          CALL  T36
          MOV   E,C
          INX   H
          CALL  T36
          MOV   D,C
          INX   H
          CALL  T36
          MOV   B,C
          INX   H
          CALL  T36
          MOV   A,C
          MOV   C,B
          MOV   B,A
          MOV   A,C
          SUB   E
          MOV   C,A
          MOV   A,B
          SBB   D
          MOV   B,A
          DAD   B
          LXI   B,r09
          DAD   B
          POP   D
          JMP   FRSCAN

q07:      DW    0E657h ;начальный адрес файла (заполняет FINDRAM)
; --- Сдвинуть указатель первого свободного места на A секторов ---
; d1B = логический сектор (0..15), d1C = дорожка (цил*2+сторона); при
; переполнении младшего полубайта единица уходит в дорожку (16 секторов
; переходят на следующую сторону/цилиндр).
ADVPTR:   PUSH  D
          XCHG
          MOV   D,A
          ANI   0F0h
          RRC
          RRC
          RRC
          RRC
          ADD   H   ;целые 16 секторов - сразу в дорожку
          MOV   H,A
          MOV   A,D
          ANI   0Fh
          ADD   L   ;остаток - в номер сектора
          MOV   D,A
          ANI   0F0h
          JZ    ADVNC2
          INR   H   ;перенос полубайта = +1 дорожка
ADVNC2:   MOV   A,D
          ANI   0Fh
          MOV   L,A
          SHLD  d1B ;0DCE1h
          POP   D
          RET

; --- Записать на диск обновленный каталог и системный сектор ---
; Страница каталога (B = 0D4..0DB -> физ.R1..R8) и образ служебного
; сектора (d1A -> физ.R9). Именно здесь терялся системный сектор: обе
; записи идут подряд, и до исправления WRSECT вторая команда подавалась,
; пока ВГ93 еще дописывала CRC первой - команда игнорировалась, занятое
; место не фиксировалось ("второй файл поверх первого").
WRCAT:    XRA   A
          STA   pF2    ;сторона 0
          CALL  FDCCMD ;RESTORE (A=0)
          ANA   A
          JNZ   CWQUIT
          MOV   A,B
          SUI   0D3h   ;страница буфера -> номер сектора (0D4->R1 ... 0DB->R8)
          STA   pEA
          MOV   H,B
          MVI   L,00h
          CALL  WRSECT ;записать страницу каталога
          LDA   pE8
          ANI   38h    ;ошибки записи?
          JNZ   CATWERR
          MVI   A,09h  ;регистр сектора = 9: физ.R9 - системный сектор
          STA   pEA
          LXI   H,d1A  ;0DC00h
          CALL  WRSECT ;записать системный сектор (фиксация занятого места!)
          LDA   pE8
          ANI   38h
          JNZ   CATWERR
          RET

CATWERR:  LXI   H,b01 ;0E3A3h
          CALL  C18
          LXI   H,s1E
          CALL  C18
CWQUIT:   CALL  C03
          POP   H
          JMP   RDCAT

s1E:      DB    ' Ошибка записи каталога !!!',00h
; --- Записать один сектор (256 байтов) с (HL), команда 0A4h ---
; По байтам синхронизируемся через HOLD (pF0). После цикла записи обязаны
; дождаться снятия BUSY (испр.2026-12-07, см. шапку).
WRSECT:   PUSH  B
          MVI   D,00h
          LXI   B,pEB
          MVI   A,0A4h  ;WRITE SECTOR
          STA   pE8
WSBSY:    LDA   pE8
          RRC
          JNC   WSBSY   ;ждать BUSY
WSBYTS:   STA   pF0
          MOV   A,M
          STAX  B       ;байт данных в pEB
          INX   H
          DCR   D
          JNZ   WSBYTS
          MVI   A,0Fh
WSPAUSE:  DCR   A
          JNZ   WSPAUSE
          CALL  WAITRDY ;испр.2026-12-07: дождаться конца записи (снятия BUSY);
          POP   B       ;ВГ93 после последнего байта еще дописывает CRC, и поданная
          RET           ;в этот хвост команда молча теряется (второй файл писался
	                    ;поверх первого - не обновлялся системный сектор)

; --- Мультизапись: записать A секторов подряд с (HL), команда 0B4h ---
; По ходу опрашиваются ошибки каждого сектора; конец цепочки -
; Force Interrupt (D8h) и ожидание снятия BUSY (поэтому после WRDATA данные
; всегда дописаны до конца - в отличие от одиночной WRSECT до исправления).
WRMULT:   PUSH  B
          PUSH  D
          MOV   E,A
          MVI   D,00h
          LXI   B,pEB
          MVI   A,0B4h  ;WRITE MULTIPLE SECTOR
          STA   pE8
WMBUSY:   LDA   pE8
          RRC
          JNC   WMBUSY  ;ждать BUSY
WMBYTS:   STA   pF0
          MOV   A,M
          STAX  B       ;байт данных в pEB
          INX   H
          DCR   D
          JNZ   WMBYTS
          MVI   A,0Fh
WMPAUSE:  DCR   A
          JNZ   WMPAUSE
          LDA   pE8
          ANI   38h     ;ошибка записи?
          JNZ   WMERR
          DCR   E
          JNZ   WMBYTS
WMFI:     MVI   A,0D8h
          STA   pE8     ;Force Interrupt
WMFINWT:  LDA   pE8
          RRC
          JC    WMFINWT ;ждать снятия BUSY
          MOV   A,E
          POP   D
          POP   B
          RET

WMERR:    STA   q04
          PUSH  PSW
          DCR   H
          POP   PSW
          JMP   WMFI

; --- Записать B секторов данных файла с 0000 на диск ---
; Вход: A = дорожка (цил*2+сторона), C = первый логический сектор,
; B = число секторов. Само разбиение по дорожкам/сторонам - как в RDLOAD
; (через RAR/CMA и шаг внутрь 50h), данные идут цепочкой WRMULT.
WRDATA:   PUSH  D
          PUSH  H
          STC
          CMC
          LXI   H,r00
          INR   C
          RAR
          MVI   D,0FFh
          JC    WDINIT
          MVI   D,00h
WDINIT:   CALL  FDCCMD
          ANA   A
          JNZ   WDFAIL
          MOV   A,C
          STA   pEA    ;первый физ.сектор на этой стороне
          MOV   A,D
          STA   pF2    ;сторона
          MVI   A,11h
          SUB   C
          CMP   B
          JC    WDCAP
          MOV   A,B
WDCAP:    MOV   E,A    ;секторов в этом заходе
WDCHUNK:  CALL  WRMULT
          JNZ   WDPROMPT
          MOV   A,B
          SUB   E
          MOV   B,A
          JZ    WDDONE
          MOV   C,A
          MVI   A,01h
          STA   pEA
          MOV   A,D
          CMA
          MOV   D,A
          STA   pF2
          ANA   A
          JNZ   WDCAP16
          MVI   A,50h
          CALL  FDCCMD ;шаг внутрь на следующий цилиндр
          ANA   A
          JNZ   WDFAIL
WDCAP16:  MOV   A,C
          CPI   11h
          JC    WDCAP
          MVI   A,10h
          JMP   WDCAP

WDFAIL:   CALL  C03
          JMP   WDQUIT

WDDONE:   XRA   A
          STA   pF2
          POP   H
          POP   D
          RET

WDPROMPT: PUSH  H
          LXI   H,b01   ;0E3A3h
          CALL  C18
          LXI   H,s1F
          CALL  C18
          POP   H
          CALL  C03
          CPI   1Fh     ;СТР - отмена
          JZ    WDQUIT
          MOV   A,C
          JMP   WDCHUNK ;повтор

WDQUIT:   XRA   A
          STA   pF2
          POP   H
          POP   H
          POP   H
          JMP   RDCAT

s1F:      DB    ' Ошибка записи ( СТР-отмена) ',00h
ABOUT:    CALL  C4E
          LXI   H,s20
          CALL  C18
          CALL  C03
          RET

s20:      DB    0Ah,0Ah,0Ah,0Dh,0AFh
          DB    '   Программа создана студентом Таганрогского Радиотехнического '
          DB    0Ah,0Dh
          DB    '                          Университета'
          DB    0Ah,0Ah,0Ah,0Dh,
          DB    '                Шевцовым Александром Викторовичем'
          DB    0Ah,0Ah,0Dh,
          DB    '       352650, г. Апшеронск, Соц-городок, дом 31, кв. 17'
          DB    0ABh,00h
LSINIT:   LDA   q0D
          ORA   A
          JNZ   LSJUMP
          LXI   H,d02 ;0610h
          STA   q09
          SHLD  q08
          MVI   A,01h
          STA   q0B
          STA   q0D
          LDA   q09
LSDRAW:   CALL  LSCYCLE
          LHLD  q08
          CALL  INVERT
          RET

LSJUMP:   LDA   q08+1h
          MVI   H,06h
          SUB   H
          MOV   H,A
          LDA   q09
          SUB   H
          MOV   H,A
          MVI   A,01h
          STA   q0B
          MOV   A,H
          LXI   H,d02 ;0610h
          JMP   LSDRAW

UPDRAW:   LDA   q09
          ORA   A
          RZ
          DCR   A
          STA   q09
          LHLD  q08
          CALL  INVERT
          MOV   A,H
          CPI   06h
          JZ    UPTOP
          DCR   H
          SHLD  q08
          CALL  INVERT
          RET

UPTOP:    DCR   H
          CALL  C3C
          MVI   A,91h
          CALL  C0F
          LHLD  q08
          CALL  C3C
          LDA   q09
          CALL  DRWROW
          LHLD  q08
          CALL  INVERT
          RET

DNDRAW:   XRA   A
          STA   q0B
          LDA   q09
          INR   A
          CALL  DRWROW
          MVI   A,01h
          STA   q0B
          RZ
          LDA   q09
          INR   A
          STA   q09
          LHLD  q08
          CALL  INVERT
          MOV   A,H
          CPI   17h
          JZ    DNBTM
          INR   H
          SHLD  q08
          CALL  INVERT
          RET

DNBTM:    LXI   H,d01 ;0510h
          CALL  C3C
          MVI   A,9Ah
          CALL  C0F
          LXI   H,d06 ;1710h
          PUSH  H
          CALL  C3C
          LDA   q09
          CALL  DRWROW
          POP   H
          CALL  INVERT
          RET

LSCYCLE:  PUSH  H
          CALL  C3C
          CALL  DRWROW
          POP   H
          RZ
          INR   A
          INR   H
          MOV   C,A
          MOV   A,H
          CPI   18h
          MOV   A,C
          RZ
          JMP   LSCYCLE

q08:      DW    0E8CAh
q09:      DB    0E9h
DRWROW:   STA   q0A
          PUSH  B
          PUSH  D
          CALL  ROWCALC
          MOV   D,H
          MOV   E,L
          LDA   q0B
          ORA   A
          JZ    DREMPTY
          MOV   A,M
          ORA   A
          JZ    DRWEND
          CPI   01h
          JZ    DRWDEL
          MOV   C,A
          XRA   A
          STA   q0C
          MOV   A,C
DRWCHAR:  MVI   B,08h
DRWCH2:   CALL  C0F
          INX   H
          MOV   A,M
          DCR   B
          JNZ   DRWCH2
          PUSH  PSW
          LDA   q0C
          ORA   A
          CNZ   C09
          POP   PSW
          MVI   C,20h
          CALL  C09
          CALL  C0F
          CALL  C09
          CALL  C09
          CALL  C09
          MVI   B,02h
DRWSIZE:  INX   H
          INX   H
          MOV   A,M
          CALL  C15
          DCX   H
          MOV   A,M
          CALL  C15
          INX   H
          CALL  C09
          CALL  C09
          CALL  C09
          DCR   B
          JNZ   DRWSIZE
          CALL  C09
          INX   H
          MOV   A,M
          CALL  C15
          XCHG
          LDA   q0C
          ADI   0F5h
DRWEND:   POP   D
          POP   B
          LDA   q0A
          RET

DREMPTY:  MOV   A,M
          ORA   A
          JMP   DRWEND

DRWDEL:   MVI   A,0Eh
          STA   q0C
          MVI   C,8Ah
          CALL  C09
          JMP   DRWCHAR

q0A:      DB    6Fh
q0B:      DB    0C3h
q0C:      DB    04h
q0D:      DB    0EAh
INVERT:   PUSH  PSW
          PUSH  H
          PUSH  D
          INR   H
          MVI   L,00h
INVL1:    DCR   H
          JZ    INVL2
          MOV   A,L
          ADI   0Ah
          MOV   L,A
          JMP   INVL1

INVL2:    MVI   H,98h
          MVI   D,20h
INVL3:    MVI   E,0Ah
INVL4:    MOV   A,M
          CMA
          MOV   M,A
          INR   L
          DCR   E
          JNZ   INVL4
          MOV   A,L
          SUI   0Ah
          MOV   L,A
          INR   H
          DCR   D
          JNZ   INVL3
          POP   D
          POP   H
          POP   PSW
          RET

q0E:      DW    v00 ;0CDC8h
q0F:      DB    0B2h
b02:      DB    0E0h,06h,08h,11h,2Dh,0EAh,22h,2Ah
          DB    00h
; --- F5: переименовать файл ---
; Имя вводится в b02 через командную строку ОС (C36), различающиеся
; символы переписываются прямо в запись каталога; если переименовали
; УДАЛЕННУЮ запись (первый байт был 01) - она оживает: UNDEL снимает ее
; из удаленных и возвращает в счетчик файлов.
RENAME:   LHLD  q08
          CALL  C3C
          CALL  ROWADR
          MVI   B,08h
          LXI   D,b02  ;0EA3Eh
          SHLD  q0E
          MOV   A,M
          STA   q0F    ;запомнить первый байт записи (до правки)
RNCPY:    MOV   A,M
          STAX  D
          INX   H
          INX   D
          DCR   B
          JNZ   RNCPY
          MVI   A,8Ah
          CALL  C0F
          LXI   H,b02  ;0EA3Eh
          LXI   D,d03  ;08FFh
          CALL  C36    ;ввод имени (ESC - отказ)
          JZ    RNESC
          MVI   B,08h
          LHLD  q0E
          MVI   C,00h
RNCMP:    LDAX  D
          CMP   M
          JZ    RNSAME
          MOV   M,A
          INR   C      ;сколько символов заменено
RNSAME:   INX   H
          INX   D
          DCR   B
          JNZ   RNCMP
          MVI   A,8Ah
          CALL  C0F
          MOV   A,C
          ORA   A
          JZ    PROMPT ;ничего не меняли
          LDA   q0F
          DCR   A
          MOV   B,H
          JZ    UNDEL  ;запись была удаленной (первый байт 01) - оживить
          JMP   WBACK

UNDEL:    LXI   H,d21 ;0DCF4h
          DCR   M     ;удаленных -1
          JMP   WBACK

RNESC:    MVI   A,8Ah
          CALL  C0F
          JMP   PROMPT

; --- ВК: карточка файла (чтение RDLOAD-ом и просмотр; картинки 6912 байт
; выводятся в цвете через pF8)
FILECRD:  CALL  ROWADR
          LXI   D,r0D
          DAD   D
          MOV   B,M
          INX   H
          MOV   C,M
          INX   H
          MOV   A,M
          CALL  RDLOAD
          LXI   H,d05 ;1702h
          CALL  C3C
          CALL  SCRSV
          MVI   A,0F1h
          STA   pF8
          LXI   H,d0E ;9720h
          CALL  FILLSC
          CALL  CPY8
          LXI   H,d13 ;0B820h
          CALL  FILLSC
          LXI   H,d0D ;9718h
          PUSH  H
          CALL  STRIPE
          POP   H
          LXI   D,b03 ;0EB26h
          CALL  CPY8
          LXI   H,d0F ;97E0h
          PUSH  H
          CALL  STRIPE
          POP   H
          LXI   D,b04 ;0EB2Eh
          CALL  CPY8
          LXI   H,d12 ;0B818h
          LXI   D,b05 ;0EB36h
          CALL  CPY8
          LXI   H,d14 ;0B8E0h
          LXI   D,b06 ;0EB3Eh
          CALL  CPY8
          LXI   D,r00
          LXI   H,d10 ;9820h
          CALL  IMGOUT
          CALL  IMGCLR
          LDA   d16   ;0C63Ch
          STA   pF8
          CALL  C03
          CALL  SCRRS
          JMP   PROMPT

b03:      DB    0FFh,80h,80h,9Fh,9Fh,98h,98h,99h
b04:      DB    99h,98h,98h,9Fh,9Fh,80h,80h,0FFh
b05:      DB    0FFh,01h,01h,0F9h,0F9h,19h,19h,99h
b06:      DB    99h,19h,19h,0F9h,0F9h,01h,01h,0FFh
IMGOUT:   PUSH  H
          XRA   A
          STA   q11
          MOV   A,H
          ADI   20h
          MOV   B,A
IMGLP1:   MVI   A,08h
          MOV   C,A
          STA   q10
IMGLP2:   LDAX  D
          MOV   M,A
          INX   D
          INR   H
          MOV   A,H
          CMP   B
          JNZ   IMGLP2
          MOV   A,H
          SUI   20h
          MOV   H,A
          MVI   A,08h
          ADD   L
          MOV   L,A
          DCR   C
          JNZ   IMGLP2
          LDA   q10
          DCR   A
          STA   q10
          JZ    IMGPASS
          MOV   A,L
          SUI   3Fh
          MOV   L,A
          MVI   C,08h
          JMP   IMGLP2

IMGPASS:  MOV   A,L
          SUI   07h
          MOV   L,A
          LDA   q11
          INR   A
          STA   q11
          CPI   03h
          JNZ   IMGLP1
          POP   H
          RET

q10:      DB    76h
q11:      DB    0E1h
q12:      DB    3Eh
q13:      DB    1Fh
IMGCLR:   PUSH  H
          MVI   A,18h
          STA   q13
ICPASS:   PUSH  H
          MVI   A,20h
          STA   q12
ICROW:    LDAX  D
          RRC
          RRC
          RRC
          MOV   C,A
          ANI   0AEh
          MOV   B,A
          MOV   A,C
          ANI   49h
          MOV   C,A
          MOV   A,B
          RLC
          JC    ICFIX
          ANI   04h
          ORA   C
ICBYTS:   MOV   C,A
          MOV   A,B
          RRC
          MOV   B,A
          ANI   12h
          ORA   C
          MOV   C,A
          MOV   A,B
          RRC
          RRC
          RRC
          ANI   80h
          ORA   C
          STA   pF8
          MVI   C,08h
          PUSH  H
ICCPY:    MOV   A,M
          MOV   M,A
          INX   H
          DCR   C
          JNZ   ICCPY
          POP   H
          INX   D
          INR   H
          LDA   q12
          DCR   A
          STA   q12
          JNZ   ICROW
          POP   H
          LXI   B,r08
          DAD   B
          LDA   q13
          DCR   A
          STA   q13
          JNZ   ICPASS
          POP   H
          RET

ICFIX:    ANI   04h
          ORA   C
          ORI   20h
          JMP   ICBYTS

FILLSC:   MVI   C,0C0h
FILLLP:   MVI   M,99h
          INX   H
          DCR   C
          JNZ   FILLLP
          RET

STRIPE:   MVI   C,22h
          MVI   A,0FFh
STRPLP:   PUSH  H
          MOV   M,A
          INR   L
          CMA
          MOV   M,A
          INR   L
          MOV   M,A
          INR   L
          CMA
          MOV   M,A
          INR   L
          MOV   M,A
          INR   L
          CMA
          MOV   M,A
          INR   L
          MOV   M,A
          INR   L
          CMA
          MOV   M,A
          POP   H
          INR   H
          DCR   C
          JNZ   STRPLP
          RET

CPY8:     MVI   C,08h
CPY8LP:   LDAX  D
          MOV   M,A
          INX   H
          INX   D
          DCR   C
          JNZ   CPY8LP
          RET

SCRSV:    LXI   H,d0D ;9718h
          LXI   D,d09 ;7000h
          LXI   B,d07 ;22D0h
SSVLP1:   PUSH  B
          PUSH  H
SSVLP2:   MOV   A,M
          STAX  D
          INR   H
          INX   D
          DCR   B
          JNZ   SSVLP2
          POP   H
          POP   B
          INR   L
          DCR   C
          JNZ   SSVLP1
          RET

SCRRS:    LXI   D,d09 ;7000h
          LXI   H,d0D ;9718h
          LXI   B,d07 ;22D0h
RSLP1:    PUSH  B
          PUSH  H
RSLP2:    LDAX  D
          MOV   M,A
          INR   H
          INX   D
          DCR   B
          JNZ   RSLP2
          POP   H
          POP   B
          INR   L
          DCR   C
          JNZ   RSLP1
          RET

r00:      EQU   0000h
r03:      EQU   0003h
r08:      EQU   0008h
r09:      EQU   0009h
r0A:      EQU   000Ah
r0D:      EQU   000Dh
r10:      EQU   0010h
r15:      EQU   0015h
d00:      EQU   0402h
d01:      EQU   0510h
d02:      EQU   0610h
d03:      EQU   08FFh
d04:      EQU   1701h
d05:      EQU   1702h
d06:      EQU   1710h
d07:      EQU   22D0h
d08:      EQU   3000h
d09:      EQU   7000h
d0A:      EQU   9022h
d0B:      EQU   9033h
d0C:      EQU   9034h
d0D:      EQU   9718h
d0E:      EQU   9720h
d0F:      EQU   97E0h
d10:      EQU   9820h
d11:      EQU   9A33h
d12:      EQU   0B818h
d13:      EQU   0B820h
d14:      EQU   0B8E0h
d15:      EQU   0BF23h
d16:      EQU   0C63Ch
v00:      EQU   0CDC8h
d17:      EQU   0D245h
d18:      EQU   0D400h
d19:      EQU   0D403h
d1A:      EQU   0DC00h
d1B:      EQU   0DCE1h
d1C:      EQU   0DCE2h
d1D:      EQU   0DCE3h
d1E:      EQU   0DCE4h
d1F:      EQU   0DCE5h
d20:      EQU   0DCE6h
d21:      EQU   0DCF4h
d22:      EQU   0DCF5h
v01:      EQU   0FF88h

; ============================================================================
; Внешние подпрограммы ОС и порты
; Описания функций - из документации RAMFOS (docs/spmx/Ramfos.doc).
; ============================================================================

; --- Служебные подпрограммы ОС: экран и клавиатура (0C8xxh) ---

;ввод символа с клавиатуры, A-код (не изм. HL, DE, BC)
C03:      EQU   0C803h

;С-код символа на экран (не изм. HL, DE, BC, AF)
C09:      EQU   0C809h

;A-код символа на экран (не изм. HL, DE, BC, AF)
C0F:      EQU   0C80Fh

;A-код байта в HEX виде на экран (не изм. HL, DE, BC, AF)
C15:      EQU   0C815h

;HL-вывод строки символов на экран, до нулевого байта (не изм. DE, BC)
C18:      EQU   0C818h

;ввод командной строки:
;  в HL задается начальный адрес буфера,
;  в D - длина буфера (00-FFh),
;  в Е - режим: при E=00h перемещение курсора влево идет с очисткой
;       знакоместа, а вправо блокируется; при E=XXh - режим без очистки
;       знакоместа, при перемещении вправо на экран выводится содержимое
;       буфера до не символьного кода.
;Работа ПП прерывается клавишами с кодом 00-1Fh (в буфер не записываются).
;При этом код 1Fh <CTP> сопровождается флагом нуля (и не переноса),
;код 0Dh <BK> - флагом переноса (и не нуль),
;а остальные коды - флагом не перенос.
;По выходе из ПП в DE возвращается начальный адрес буфера,
;в HL - адрес текущей незаполненной ячейки буфера,
;в A - последний введенный код.
;Если код 0Dh <BK> и если были введены символы,
;то присутствует еще и флаг минус, иначе плюс.
;(не изм. ВС)
C36:      EQU   0C836h

;установка курсора:
;  Н - номер строки (00-18h),
;  L - номер позиции курсора (00-3Fh).
;(не изм. HL, DE, BC, AF)
C3C:      EQU   0C83Ch

;полное стирание экрана (не изм. HL, DE, BC, AF)
C4E:      EQU   0C84Eh

; --- Системные функции ОС RAM-диска (0F8xxh) ---------------------------------
;T45 и T00 добавлены 2026-12-07: в листинге использовались, но EQU
;для них не было (входы монитора RAM-диска на странице FF).

;запрос файла: флаг - нуль, если прервано;
;иначе файл загружен, тогда в HL - начальный адрес загрузки,
;в DE - конечный адрес загрузки.
T24:      EQU   0F824h

;установка типа файла, HL - нач.адрес;
;подпрограмма использует первые три символа.
;(не изм. HL, DE, BC, AF)
T2D:      EQU   0F82Dh

;чтение байта с RAM/ROM диска:
;  в HL задается адрес диска,
;  в A - номер страницы диска тремя младшими битами (D0...D2),
;  бит D7=1(0) задает ROM/RAM диск,
;  в C - полученный код.
;(не изм. HL, DE, B, A)
T36:      EQU   0F836h

;сохранение файла в бездиалоговом режиме:
;HL - нач.адрес, DE - кон.адрес; в итоге:
;флаг перенос - диск мал, иначе выполнено
T3F:      EQU   0F83Fh

;коррекция начального адреса загрузки текущего файла: HL - адрес
T42:      EQU   0F842h

;установка имени сохраняемого файла: в HL задается адрес буфера
;(не изм. HL, DE, BC, AF)
T48:      EQU   0F848h

;имя последнего сохраненного файла: HL - буфер
T45:      EQU   0F845h

;возврат в монитор (выход по ESC)
T00:      EQU   0F800h

; --- Порты ---

;клавиатура (580BB55A)
pE1:      EQU   0FFE1h

;контроллер дисковода (КР1818ВГ93)
pE8:      EQU   0FFE8h
pE9:      EQU   0FFE9h
pEA:      EQU   0FFEAh
pEB:      EQU   0FFEBh

;дополнительные порты контроллера дисковода
pF0:      EQU   0FFF0h
pF2:      EQU   0FFF2h

;порт контроллера цвета
pF8:      EQU   0FFF8h

          END