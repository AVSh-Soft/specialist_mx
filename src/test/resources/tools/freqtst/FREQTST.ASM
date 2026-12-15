;=============================================================================
; FREQTST.ASM - пробник рассинхронизации CPU и КР1818ВГ93 при смене тактовой
;               частоты эмулятора «на лету».
;
; Зачем. Ожидание процессора в контроллере считается по времени, снятому с
; тактового генератора ДО цикла передачи байтов. Понижение частоты внутри такой
; команды делает это ожидание слишком коротким, и ВГ93 решает, что байт не
; обслужили: «Потеря данных» с обрезком записи или чтения. Штатными средствами
; CP/M этого не измерить: биос V1.6 сводит статус маской 0DDh (снимает биты 1 и 5,
; бит 2 остаётся) и отдаёт наверх одно «BAD SECTOR» без адреса, а после снятия
; BUSY порт FFF0 процессор уже не держит. Поэтому пробник сверяет содержимое сам и
; сам считает биты статуса.
;
; Что делает (циклом, до нажатия клавиши):
;   1) пишет дорожки 78 и 79 (обе стороны, секторы 1..5) позиционно-зависимым
;      рисунком: байт = K XOR i, где
;      K = 5Ah + 5*сектор + 4Bh*сторона + дорожка + 37h*блок (блок - 256 байт);
;      постоянный рисунок потерю или повтор байта не показал бы, поэтому значение
;      зависит и от сектора, и от номера байта;
;   2) читает то же самое и сравнивает на лету, считая расхождения и запоминая
;      первое (дорожка, сторона, сектор, смещение, ожидание/факт);
;   3) печатает счётчики состояний выполненных команд: «Потеря данных», CRC,
;      «Массив не найден», ошибки записи/защиты/готовности, таймауты ожидания
;      BUSY и число непринятых команд. Это прямой признак сбоя синхронизации,
;      расхождение данных - его следствие;
;   4) копит TICKS - число опросов статуса во всех ожиданиях: BUSY и, в режиме
;      опроса, запроса данных. В пересчёте на команду это мера механики (шаги головки,
;      её загрузка, обслуживание DRQ) в тактах процессора: если TICKS растут вместе с
;      частотой, механика привязана к времени хоста, а не к машине.
;   5) опрашивает клавиатуру (функция 6 BDOS): нажатая клавиша останавливает тест.
;
; Режимы передачи (выбор клавишей на старте):
;   '1' - по одному сектору на команду (запись A4h, чтение 80h);
;   '2' - мультирекорд (B4h / 90h), 5120 байт на команду: ожидание процессора в
;       такой команде захватывается один раз, поэтому смена частоты внутри неё
;       заметнее всего.
;
; Способы синхронизации между байтами (вторая клавиша старта):
;   'C' - как в принятом биосе V1.6 (phyrd/phywr): перед каждым байтом строб порта
;       FFF0, то есть аппаратный HOLD процессора до запроса данных. Так работают все
;       принятые программы - от биоса и ступеней загрузчика до Sinclair;
;   'P' - штатная синхронизация ВГ93: процессор сам опрашивает бит 1 статуса («Запрос
;       данных») и не трогает FFF0 вовсе. В эмуляции этот путь заложен (поток двигает
;       обращение к регистру данных, а не строб), но живьём им не пользовалась ни одна
;       программа: режим проверяет именно его и сравнивает с 'C' теми же счётчиками.
;       Так работали на «Орионе» с тактовой 2.5 МГц - там процессор успевал обслужить
;       опрос между байтами и порт ожидания не требовался; на «Специалисте MX» частота
;       ниже, и принятые программы пошли через HOLD по порту FFF0.
;
; Команда подаётся только при снятом BUSY (во время BUSY контроллер запись команды
; отвергает) и ждётся её приём; каждый этап завершается ожиданием по биту 0 статуса -
; это общий участок для обоих способов. Разница только в паузе между байтами: при 'C'
; процессор паркуется и просыпается вместе с запросом данных, при 'P' тратит такты
; машины на опрос статуса. Последний штрих в обоих способах одинаков: байт передаётся
; обращением к регистру данных, и оно-то «Запрос данных» и сбрасывает.
;
; Опрос статуса между байтами безопасен: контроллер пересчитывает индексный импульс и
; бит TRACK 00 / ПОТЕРЯ ДАННЫХ только для команд TYPE I и TYPE IV, а во время TYPE II
; (бит 7 взвед) оставляет их как есть. Частые опросы в режиме 'P' поэтому не затирают
; учтённую потерю данных. Другая особенность того же места: на пустом приводе бит 1
; жёстко единичен («датчик индекса открыт»), и в режиме 'P' любой опрос выглядит
; готовностью - такие прогоны видны по счётчику WERR/WP/NR, данные в них не показательны.
;
; Бюджет ожидания DRQ - один оборот по 65536 опросов на байт (MVI A,1 в bdyPoll). Если
; на здоровом прогоне появился DRQTO, бюджет увеличивают там же: на низкой частоте одно
; обращение к контроллеру стоит много тактов машины.
;
; Выбор привода задаётся записью в FFF3 так же, как drvsel в биосе (бит 0 - номер
; привода, биты 1-2 - триггеры доработки). Побочное действие то же, что у биоса:
; единица в бите 2 запрещает смену цвета экрана. Для привода B заменить DRVSEL на 7.
;
; Пробник обращается к контроллеру мимо BDOS, поэтому запускать его на диске,
; хвост которого не занят (перед запуском не делать SAVE/ERA), и на копии образа:
; дорожки 78/79 - последние 20 КБ (положение в образе (2*дорожка+сторона)*5*1024).
; Цель - линейный образ .odi; в FDI сектора ищутся по заголовкам и условия прогона
; другие.
;
; Кодировка исходника - UTF-8, трансляция Asm8080 с ключом '--enc utf-8'
; (см. FreqSyncSelfTest). Команды HLT нет: в этом эмуляторе она открывает окно
; отладчика.
;=============================================================================
        ORG   100h

;--- точки входа ОС ----------------------------------------------------------
bdos:    EQU   0005h      ; вызов BDOS: номер функции в C, параметр в DE

FN_CONIN EQU   1          ; чтение символа с ожиданием
FN_CONOUT EQU  2          ; вывод символа: E - код символа
FN_RAWIO EQU   6          ; прямой консольный обмен: E=0FFh - прочитать без ожидания
FN_TYPE  EQU   9          ; печать строки до '$': DE - адрес строки

;--- регистры ВГ93 и служебные защёлки (как на машине - обращаются как память)
fdccsr:  EQU   0FFE8h     ; чтение - статус, запись - команда
fdctrk:  EQU   0FFE9h     ; регистр дорожки
fdcsec:  EQU   0FFEAh     ; регистр сектора
fdcdata: EQU   0FFEBh     ; регистр данных
cpuhold: EQU   0FFF0h     ; строб: HOLD процессора до запроса данных
denlatch:EQU   0FFF1h     ; плотность (0 - двойная)
sidlatch:EQU   0FFF2h     ; сторона (1 - вторая)
drvlatch:EQU   0FFF3h     ; приводы (биты 1-2 - триггеры доработки)

DRVSEL   EQU   6          ; привод A со взведёнными битами доработки
TRK_LO   EQU   78         ; предпоследняя дорожка (вторая из двух последних)
SECLST   EQU   5          ; секторов на дорожке
BLKSCT   EQU   4          ; блоков по 256 байт в секторе
STACKSZ  EQU   128        ; собственный стек: у транзитной зоны CP/M своего стека нет

KSEC     EQU   5          ; вклад номера сектора в рисунок
KSIDE    EQU   4Bh        ; вклад стороны
KBLK     EQU   37h        ; вклад блока
KBEGIN   EQU   5Ah        ; общий сдвиг рисунка

;--- команды ВГ93 ------------------------------------------------------------
CMD_RESTR EQU  0Ch        ; восстановление с загрузкой головки
CMD_SEEK EQU   1Ch        ; поиск: U=1, h=1, шаг 6 мс
CMD_RD   EQU   80h        ; чтение записи: бит 5 = 0, сравнение стороны не требуется
CMD_RDMU EQU   90h        ; ... плюс бит 4 - мультирекорд (цепочка до конца дорожки)
CMD_WR   EQU   0A4h       ; запись записи: бит 5 = 1, бит 2 - загрузка головки (выдержка 30 мс)
CMD_WRMU EQU   0B4h       ; ... плюс бит 4 - мультирекорд
CMD_FINT EQU   0D0h       ; принудительное прерывание

;--- биты регистра статуса: те же, что ставит FloppyDiskController -----------
ST_DRQ   EQU   02h        ; бит 1 - запрос данных; в простое (TYPE I, TYPE IV) это
                          ; индексный импульс, поэтому опрашивается только внутри TYPE II
ST_LOST  EQU   04h        ; бит 2 - потеря данных (после команд TYPE II)
ST_CRC   EQU   08h        ; бит 3 - ошибка в контрольной сумме
ST_RNF   EQU   10h        ; бит 4 - массив не найден / ошибка позиционирования
ST_FLT   EQU   20h        ; бит 5 - ошибка записи / тип адресной метки / загрузка головки
ST_PROT  EQU   40h        ; бит 6 - защита от записи
ST_NRDY  EQU   80h        ; бит 7 - дисковод не готов
ST_OTHER EQU   ST_FLT+ST_PROT+ST_NRDY

W_WR     EQU   0          ; направление операции: запись
W_RD     EQU   1          ;                             проверка

;=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
; Код
;=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
start:   LXI  H,stack+STACKSZ
         SPHL              ; свой стек: CCP оставляет транзитной программе лишь
                           ; несколько байтов стека в нулевой странице, BDOS просит больше
         DI                ; обмен с ВГ93 без прерываний, как phyrd/phywr в биосе
         MVI  A,DRVSEL
         STA  drvlatch     ; выбор привода (побочно - запрет смены цвета, как у биоса)
         XRA  A
         STA  denlatch     ; двойная плотность: все образы в МФМ
         STA  iterlo
         STA  iterhi
         LDA  fdctrk       ; тень головки на входе - во что вернём её при выходе: это
         STA  savedtrk     ; ожидание биоса, а он ведёт собственную тень
         LXI  D,t_banner
         CALL prints
         LXI  D,t_tracks
         CALL prints
         MVI  A,TRK_LO
         CALL prthex
         LXI  D,t_and
         CALL prints
         MVI  A,TRK_LO+1
         CALL prthex
         LXI  D,t_prompt
         CALL prints
modelp:  MVI  C,FN_CONIN   ; функция 1 - чтение клавиши с ожиданием
         CALL bdos
         CPI  '1'
         JZ   mdOne
         CPI  '2'
         JNZ  modelp
         MVI  A,1
         JMP  mdSet
mdOne:   XRA  A
mdSet:   STA  mode
         LDA  mode
         ORA  A
         JZ   mdOneMsg
         LXI  D,t_muOn
         JMP  mdDone
mdOneMsg:LXI  D,t_sglOn
mdDone:  CALL prints

;--- чем синхронизироваться с контроллером между байтами --------------------
         LXI  D,t_syncp
         CALL prints
syncp:   MVI  C,FN_CONIN
         CALL bdos
         CPI  'C'
         JZ   syHoldMsg
         CPI  'P'
         JNZ  syncp        ; прочее - переспросить: режим должен быть назван в отчёте
syPoll:  MVI  A,1
         STA  sync
         LXI  D,t_pollOn
         CALL prints
         JMP  head0
syHoldMsg:XRA  A
         STA  sync
         LXI  D,t_holdOn
         CALL prints

;--- положение головки, от которого считаем все переходы --------------------
head0:   MVI  A,CMD_RESTR
         CALL issue        ; восстановление: головка идёт в нулевую дорожку, а регистр
         MVI  A,8          ; дорожек контроллер обнуляет по сигналу TRK00 - с нуля цели
         CALL wtbusy       ; точны, какой бы тень ни оставила предыдущая программа
         XRA  A
         STA  headtrk

;--- прогон: запись, проверка, сводка, опрос клавиши ------------------------
pass:    LXI  H,0
         SHLD badsum
         SHLD ticks
         XRA  A
         STA  cntcmd
         STA  cntlost
         STA  cntcrc
         STA  cntrnf
         STA  cntoth
         STA  cntto
         STA  cntrej
         STA  cntdrq
         LXI  D,t_iter
         CALL prints
         LHLD iterlo
         CALL prthl
         MVI  A,W_WR
         STA  wdop
         LXI  D,t_write
         CALL prints
         CALL round
         MVI  A,W_RD
         STA  wdop
         LXI  D,t_check
         CALL prints
         CALL round
         CALL report
         MVI  C,FN_RAWIO   ; функция 6 с E=FFh - чтение без ожидания; в этой сборке
         MVI  E,0FFh       ; BDOS отдаёт код символа, а не статус 0/0FFh, но ненулевой
         CALL bdos         ; возврат означает «клавиша нажата» при обоих трактовках
         ORA  A
         JNZ  quit
         LDA  iterlo
         INR  A
         STA  iterlo
         JNZ  pass
         LDA  iterhi
         INR  A
         STA  iterhi
         JMP  pass

quit:    MVI  A,CMD_FINT
         CALL issue        ; снять зависшую команду, если остановка пришлась на поток
         XRA  A
         STA  sidlatch     ; оставить первую сторону
         LDA  savedtrk     ; вернуть головку туда, где её ждёт биос: он сверяет свою
         STA  curtrk       ; тень с регистром дорожек и о наших переходах не знает
         CALL seektrk
         EI
         LXI  D,t_stop
         CALL prints
         JMP  0            ; «тёплый» старт: CCP перезапускается через вектор 0000h,
                           ; собственный стек к этому моменту уже не нужен

;--- обход двух дорожек и двух сторон ---------------------------------------
round:   XRA  A
         STA  trkidx
rLoop:   LDA  trkidx
         ADI  TRK_LO
         STA  curtrk
         STA  curside      ; сторона 0
         STA  sidlatch
         CALL seektrk
         CALL xfer
         LDA  curside
         INR  A
         STA  curside      ; сторона 1
         STA  sidlatch
         CALL seektrk
         CALL xfer
         LDA  trkidx
         INR  A
         STA  trkidx
         CPI  2
         JNZ  rLoop
         RET

;--- переход на дорожку curtrk ----------------------------------------------
seektrk: MVI  A,1
         CALL wtbusy       ; прежняя команда должна завершиться
         LDA  headtrk
         STA  fdctrk       ; регистр дорожки - тень головки: в нём прежняя дорожка
         LDA  curtrk
         STA  fdcdata      ; цель поиска - в регистр данных, как в seekcmd биоса
         STA  headtrk      ; после поиска тень совпадает с целью: шаги равны нулю
         MVI  A,CMD_SEEK
         CALL issue
         MVI  A,8          ; до 78 шагов по 6 мс - механика, а не процессор
         JMP  wtbusy       ; ожидание завершения позиционирования и загрузки головки

;--- передача пяти секторов текущей дорожки и стороны -----------------------
xfer:    XRA  A
         STA  secidx
xLoop:   LDA  secidx
         INR  A
         STA  cursec       ; номер сектора - для отчёта и для рисунка
         LDA  mode
         ORA  A
         JZ   xCmd         ; одиночный режим: команда перед каждым сектором
         LDA  secidx
         ORA  A
         JNZ  xBlk         ; мультирекорд: одна команда на цепочку, со второго
                           ; сектора только передача
xCmd:    LDA  cursec
         STA  fdcsec
         MVI  A,1
         CALL wtbusy       ; во время BUSY контроллер запись команды отвергает
         LDA  wdop
         ORA  A
         JNZ  xCmdRd
         LDA  mode
         ORA  A
         MVI  A,CMD_WR     ; MVI флагов не меняет: Z от ORA A сохраняется
         JZ   xCmdGo
         MVI  A,CMD_WRMU
         JMP  xCmdGo
xCmdRd:  LDA  mode
         ORA  A
         MVI  A,CMD_RD
         JZ   xCmdGo
         MVI  A,CMD_RDMU
xCmdGo:  CALL issue
         LDA  cntcmd
         INR  A
         STA  cntcmd
xBlk:    XRA  A
         STA  curblk
xB0:     CALL kcalc
         MOV  B,A          ; B - константа блока, C - номер байта в блоке
         LDA  wdop
         ORA  A
         JNZ  xBlkRd
         LXI  H,fdcdata
         CALL wrblk
         JMP  xBlkN
xBlkRd:  LXI  H,fdcdata
         CALL rdblk
xBlkN:   LDA  curblk
         INR  A
         STA  curblk
         CPI  BLKSCT
         JNZ  xB0
         LDA  mode
         ORA  A
         JNZ  xSecN        ; в мультирекорде цепочка продолжается той же командой
         MVI  A,1
         CALL wtbusy
         LDA  fdccsr
         CALL tally
         CALL tick
xSecN:   LDA  secidx
         INR  A
         STA  secidx
         CPI  SECLST
         JNZ  xLoop
         LDA  mode
         ORA  A
         JZ   xRet
         MVI  A,2          ; конец цепочки: следующий сектор ищется до индексного импульса
         CALL wtbusy
         LDA  fdccsr
         CALL tally
         CALL tick
xRet:    RET

;--- константа текущего блока в A -------------------------------------------
; K = KBEGIN + KSEC*сектор + KSIDE*сторона + дорожка + KBLK*блок
kcalc:   LDA  cursec
         MOV  E,A
         ADD  E
         ADD  E
         ADD  E
         ADD  E            ; A = KSEC*сектор (умножения в i8080 нет)
         MOV  E,A
         LDA  curside
         ORA  A
         JZ   kcSide
         MVI  A,KSIDE
         ADD  E
         MOV  E,A
kcSide:  LDA  curtrk
         ADD  E
         MOV  E,A
         LDA  curblk         ; вклад блока: KBLK, сложенное curblk раз
         MOV  C,A
         ORA  A
         JZ   kcTot          ; блок 0 вклада не даёт
         MVI  A,0
kcBlk:   ADI  KBLK
         DCR  C
         JNZ  kcBlk
kcTot:   ADD  E
         ADI  KBEGIN
         RET

;--- блок 256 байт в регистр данных -----------------------------------------
wrblk:   MVI  C,0
wbLoop:  CALL bdy          ; ожидание готовности принять байт - HOLD или опрос DRQ
         MOV  A,B
         XRA  C            ; байт = K XOR i
         MOV  M,A          ; обращение к регистру данных сбрасывает «Запрос данных»
         INR  C
         JNZ  wbLoop
         RET

;--- блок 256 байт из регистра данных со сверкой ----------------------------
rdblk:   MVI  C,0
rbLoop:  CALL bdy          ; ожидание байта - HOLD или опрос DRQ
         MOV  A,M          ; приём байта сбрасывает «Запрос данных»
         MOV  D,A          ; D - фактический байт
         MOV  A,B
         XRA  C            ; ожидаемый
         MOV  E,A
         MOV  A,D
         SUB  E
         JZ   rbNext
         MOV  A,D
         STA  mgot
         MOV  A,E
         STA  mexp
         MOV  A,C
         STA  midx
         CALL badrec
rbNext:  INR  C
         JNZ  rbLoop
         RET

;--- учёт первого расхождения -----------------------------------------------
badrec:  PUSH PSW
         PUSH H
         LHLD badsum
         INR  L
         JNZ  br1
         INR  H
br1:     SHLD badsum
         MOV  A,H
         ORA  A
         JNZ  br2
         CPI  1
         JNZ  br2          ; подробности пишутся только для первого расхождения
         LDA  curtrk
         STA  badtrk
         LDA  curside
         STA  badside
         LDA  cursec
         STA  badsec
         LDA  curblk
         STA  badblk
         LDA  midx
         STA  badidx
         LDA  mexp
         STA  badexp
         LDA  mgot
         STA  badgot
br2:     POP  H
         POP  PSW
         RET

;--- счётчики состояний -----------------------------------------------------
tally:   STA  lstst
         ANI  ST_LOST
         JZ   ta1
         LDA  cntlost
         INR  A
         STA  cntlost
ta1:     LDA  lstst
         ANI  ST_CRC
         JZ   ta2
         LDA  cntcrc
         INR  A
         STA  cntcrc
ta2:     LDA  lstst
         ANI  ST_RNF
         JZ   ta3
         LDA  cntrnf
         INR  A
         STA  cntrnf
ta3:     LDA  lstst
         ANI  ST_OTHER
         JZ   ta4
         LDA  cntoth
         INR  A
         STA  cntoth
ta4:     RET

tick:    LDA  wdop
         ORA  A
         JZ   tkW
         MVI  A,'r'
         JMP  tkP
tkW:     MVI  A,'w'
tkP:     JMP  putc

;--- подача команды: запись регистра и ожидание, что команда принята ---------
; Во время BUSY контроллер запись команды отвергает (writeByte_case 0), поэтому
; молча принявшаяся «в пустоту» команда выглядела бы как зависший обмен.
issue:   STA  fdccsr
         MVI  A,0Ah        ; короткая выдержка, как fdcput в биосе
isDelay: DCR  A
         JNZ  isDelay
         PUSH H
         LXI  B,0
isWait:  LDA  fdccsr
         RRC               ; бит 0 - BUSY: команда взята в работу
         JC   isDone
         DCX  B
         MOV  A,B
         ORA  C
         JNZ  isWait
         LDA  cntrej       ; не дождались взведения BUSY - команда отклонена
         INR  A
         STA  cntrej
isDone:  POP  H
         RET

;--- ожидание готовности контроллера передать или принять байт --------------
; sync=0 - строб FFF0: процессор стоит в аппаратном HOLD до запроса данных, как в
; phyrd/phywr биоса V1.6. sync=1 - штатная синхронизация ВГ93: опрос бита 1 статуса
; без обращения к FFF0. Вызывающий цикл после ожидания трогает регистр данных - и в
; том, и в другом способе именно он снимает запрос. B и HL вызывающего цикла (константа
; блока и адрес регистра) сохраняются, A не сохраняется: байт вычисляется после ожидания.
bdy:     LDA  sync
         ORA  A
         JNZ  bdyPoll
         STA  cpuhold      ; значение не учитывается, важен сам строб
         RET
bdyPoll: MVI  A,1          ; на каждый байт хватает одного оборота по 65536 опросов:
         JMP  wtdrq        ; в штатном ходе DRQ уже взвед и первый же опрос выходной

;--- ожидание взведения «Запроса данных» (бит 1) при штатной синхронизации ---
; A - число попыток по 65536 опросов; по истечении всех растёт cntdrq, и передача
; продолжается без готовности: дальше её увидят счётчики потери данных и таймаутов.
; Бюджет, как и в wtbusy, размечен опросами, то есть тактами машины. Опросы копятся в
; ticks - иначе два способа синхронизации было бы не с чем сравнить.
wtdrq:   PUSH PSW
         PUSH H
         PUSH B
         STA  wtmul
         LXI  D,0          ; DE - число сделанных опросов (для HL в i8080 нет INX)
wdOut:   LXI  B,0
wdLoop:  LDA  fdccsr
         ANI  ST_DRQ
         JNZ  wdDone       ; запрос данных взвед - байт готов к переносу
         INX  D
         DCX  B
         MOV  A,B
         ORA  C
         JNZ  wdLoop
         LDA  wtmul
         DCR  A
         STA  wtmul
         JNZ  wdOut
         LDA  cntdrq
         INR  A
         STA  cntdrq
wdDone:  LDA  ticks
         ADD  E
         STA  ticks
         LDA  tickshi
         ADC  D
         STA  tickshi
         POP  B
         POP  H
         POP  PSW
         RET

;--- ожидание снятия BUSY (бит 0 статуса) -----------------------------------
; A - число попыток по 65536 опросов; когда все израсходованы, растёт cntto.
; Бюджет считается в опросах, то есть в тактах эмулятора, а не во времени хоста:
; при разной частоте эти шкалы расходятся, и различать их - цель прогона.
; Число сделанных опросов копится в ticks - это мера механики в тактах машины.
wtbusy:  PUSH PSW
         PUSH H
         STA  wtmul
         LXI  D,0          ; DE - счётчик опросов (для HL в i8080 нет INX)
wsOut:   LXI  B,0
wsLoop:  LDA  fdccsr
         RRC
         JNC  wsDone       ; BUSY снят - команда завершена
         INX  D
         DCX  B
         MOV  A,B
         ORA  C
         JNZ  wsLoop
         LDA  wtmul
         DCR  A
         STA  wtmul
         JNZ  wsOut
         LDA  cntto
         INR  A
         STA  cntto
wsDone:  LDA  ticks
         ADD  E
         STA  ticks
         LDA  tickshi
         ADC  D
         STA  tickshi
         POP  H
         POP  PSW
         RET

;--- печать -----------------------------------------------------------------
prints:  MVI  C,FN_TYPE    ; DE - адрес строки до '$'
         JMP  bdos

putc:    PUSH PSW          ; символ в A
         PUSH H
         MOV  E,A
         MVI  C,FN_CONOUT
         CALL bdos
         POP  H
         POP  PSW
         RET

prthex:  PUSH PSW          ; байт в A - двумя hex-цифрами
         STC
         CMC               ; сброс переноса перед сдвигами
         RAR
         RAR
         RAR
         RAR
         ANI  0Fh
         CALL prtnib
         POP  PSW
         ANI  0Fh
         JMP  prtnib

prtnib:  CPI  10
         JC   pnDec
         ADI  'A'-'9'-1
pnDec:   ADI  '0'
         JMP  putc

prthl:   PUSH H            ; слово HL - четырьмя hex-цифрами
         MOV  A,H
         CALL prthex
         POP  H            ; BDOS перезаписывает HL, поэтому вторую половину берём после стека
         MOV  A,L
         JMP  prthex

;--- сводка прогона ---------------------------------------------------------
; Первая строка называет оба выбранных режима: без них протокол прогона нельзя
; сопоставить с другим прогоном (частота в него не входит, её записывает ведущий).
report:  LXI  D,t_cr
         CALL prints
         LXI  D,t_md
         CALL prints
         LDA  mode
         ORA  A
         MVI  A,'1'                ; MVI флагов не меняет: Z от ORA A сохранён
         JZ   rpMd
         MVI  A,'2'
rpMd:    CALL putc
         LXI  D,t_sy
         CALL prints
         LDA  sync
         ORA  A
         MVI  A,'C'
         JZ   rpSy
         MVI  A,'P'
rpSy:    CALL putc
         LXI  D,t_cmd
         CALL prints
         LDA  cntcmd
         CALL prthex
         LXI  D,t_lost
         CALL prints
         LDA  cntlost
         CALL prthex
         LXI  D,t_crc
         CALL prints
         LDA  cntcrc
         CALL prthex
         LXI  D,t_rnf
         CALL prints
         LDA  cntrnf
         CALL prthex
;--- вторая строка сводки: экран «Специалиста» 64 знака, целиком сводка в него не влезала
         LXI  D,t_cr
         CALL prints
         LXI  D,t_oth
         CALL prints
         LDA  cntoth
         CALL prthex
         LXI  D,t_to
         CALL prints
         LDA  cntto
         CALL prthex
         LXI  D,t_rej
         CALL prints
         LDA  cntrej
         CALL prthex
         LXI  D,t_drqto
         CALL prints
         LDA  cntdrq
         CALL prthex
         LXI  D,t_ticks
         CALL prints
         LHLD ticks
         CALL prthl
         LXI  D,t_cr
         CALL prints
         LXI  D,t_lastst
         CALL prints
         LDA  lstst
         CALL prthex
         LXI  D,t_mism
         CALL prints
         LHLD badsum
         CALL prthl
         LDA  badsum
         MOV  C,A
         LDA  badsumhi
         ORA  C
         JZ   rpEnd
         LXI  D,t_first
         CALL prints
         LDA  badtrk
         CALL prthex
         LXI  D,t_side
         CALL prints
         LDA  badside
         CALL prthex
         LXI  D,t_sec
         CALL prints
         LDA  badsec
         CALL prthex
         LXI  D,t_ofs
         CALL prints
         LDA  badidx
         MOV  L,A
         LDA  badblk
         MOV  H,A
         CALL prthl
         LXI  D,t_want
         CALL prints
         LDA  badexp
         CALL prthex
         LXI  D,t_got
         CALL prints
         LDA  badgot
         CALL prthex
rpEnd:   LXI  D,t_key
         CALL prints
         RET

codeend: EQU   $           ; граница кода: самопроверка ищет здесь HLT, которого
                           ; в программе быть не может (в этом эмуляторе HLT открывает
                           ; окно отладчика)
;=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
; Рабочие ячейки (нули входят в образ вместе с DS)
;=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
mode:    DS  1             ; 0 - по сектору на команду, 1 - мультирекорд
sync:    DS  1             ; 0 - строб FFF0 (HOLD CPU, как в биосе), 1 - опрос бита DRQ
wdop:    DS  1             ; 0 - запись, 1 - проверка
iterlo:  DS  1             ; номер прогона
iterhi:  DS  1
trkidx:  DS  1             ; 0 - дорожка TRK_LO, 1 - TRK_LO+1
secidx:  DS  1             ; 0..SECLST-1 внутри передачи
curblk:  DS  1             ; 0..BLKSCT-1 внутри сектора
curtrk:  DS  1             ; дорожка текущей операции
headtrk: DS  1             ; дорожка, где реально стоит головка: регистр дорожки ВГ93 -
                           ; её тень, поэтому цель поиска живёт в регистре данных
savedtrk:DS  1             ; тень головки при входе: её и оставляем при выходе
curside: DS  1             ; сторона текущей операции
cursec:  DS  1             ; сектор текущей операции (1..SECLST)
cntcmd:  DS  1             ; поданных команд за прогон
cntlost: DS  1             ; «Потеря данных»
cntcrc:  DS  1             ; ошибка контрольной суммы
cntrnf:  DS  1             ; «Массив не найден»
cntoth:  DS  1             ; ошибка записи / защита / не готов
cntto:   DS  1             ; таймаутов ожидания BUSY
cntrej:  DS  1             ; команд, не взведших BUSY
cntdrq:  DS  1             ; таймаутов ожидания «Запроса данных» в режиме опроса
lstst:   DS  1             ; статус последней учтённой команды
wtmul:   DS  1             ; счётчик попыток в wtbusy и wtdrq
mexp:    DS  1             ; ожидаемый байт текущего расхождения
mgot:    DS  1             ; принятый байт текущего расхождения
midx:    DS  1             ; номер байта в блоке
ticks:   DS  1             ; опросов статуса в ожиданиях BUSY и DRQ (младший байт)
tickshi: DS  1             ;                                             старший
badsum:  DS  1             ; всего расхождений за прогон (младший байт)
badsumhi:DS  1             ;                                      старший байт
badtrk:  DS  1             ; первое расхождение: дорожка
badside: DS  1             ;                     сторона
badsec:  DS  1             ;                     сектор
badblk:  DS  1             ;                     номер блока (печатается старшим байтом)
badidx:  DS  1             ;                     номер байта в блоке (младший байтом)
badexp:  DS  1             ;                     ожидаемое значение
badgot:  DS  1             ;                     принятое значение

;--- собственный стек -------------------------------------------------------
stack:   DS  STACKSZ

;=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
; Строки вывода (латиница: не зависят от кодировки экрана и раскладки клавиатуры)
;=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-=-
t_banner:DB   0Dh,0Ah,'FREQTST V1.2  CPU/VG93 SYNC AT CLOCK SWITCH','$'
t_tracks:DB   'OVERWRITES TRACKS ','$'
t_and:   DB   ' AND ','$'
t_prompt:DB   0Dh,0Ah,'MODE: 1=ONE SECTOR/COMMAND  2=MULTI  ?','$'
t_sglOn: DB   0Dh,0Ah,'MODE = ONE SECTOR PER COMMAND','$'
t_muOn:  DB   0Dh,0Ah,'MODE = MULTI (5120 BYTES/COMMAND)','$'
t_syncp: DB   0Dh,0Ah,'SYNC: C=CPU HOLD VIA FFF0  P=POLL DRQ  ?','$'
t_holdOn:DB   0Dh,0Ah,'SYNC = CPU HOLD (FFF0 STROBE, AS IN BIOS)','$'
t_pollOn:DB   0Dh,0Ah,'SYNC = POLL DRQ (STANDARD VG93 HANDSHAKE)','$'
t_iter:  DB   0Dh,0Ah,'== RUN ','$'
t_write: DB   '  WRITE ','$'
t_check: DB   '  VERIFY ','$'
t_cr:    DB   0Dh,0Ah,'$'
t_md:    DB   '  MODE=','$'
t_sy:    DB   ' SYNC=','$'
t_cmd:   DB   '  CMD=','$'
t_lost:  DB   '  LOST=','$'
t_crc:   DB   '  CRC=','$'
t_rnf:   DB   '  RNF=','$'
t_oth:   DB   '  WERR/WP/NR=','$'
t_to:    DB   '  BUSYTO=','$'
t_rej:   DB   '  CMDREJ=','$'
t_drqto: DB   ' DRQTO=','$'
t_ticks: DB   '  TICKS=','$'
t_lastst:DB   '  LAST STATUS=','$'
t_mism:  DB   0Dh,0Ah,'  MISMATCH=','$'
t_first: DB   0Dh,0Ah,'  FIRST: TRK=','$'
t_side:  DB   ' SIDE=','$'
t_sec:   DB   ' SEC=','$'
t_ofs:   DB   ' BLK/BYTE=','$'
t_want:  DB   ' WANT=','$'
t_got:   DB   ' GOT=','$'
t_key:   DB   0Dh,0Ah,'  PRESS ANY KEY TO STOP, OTHERWISE NEXT RUN','$'
t_stop:  DB   0Dh,0Ah,'STOP','$'
         END
