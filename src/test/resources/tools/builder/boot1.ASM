;----------------------------------------------------------------------
;Загрузчик boot-сектора V1.2  *AVSh*
; Первая ступень загрузки CP/M. Код лежит со смещения 20h образа диска
; (первые 32 байта - информационный заголовок с переходом на E420h) и
; исполняется из буфера E400 основной страницы: ПЗУ-загрузчик копирует
; туда начало образа.
; Основной поток: очистка экрана, настройка ВГ93 - сторона 2, привод 1,
; SEEK на дорожку 1 (команда 1Ch), затем чтение командой 84h (Type II):
; 1024 байта потоком из порта данных ложатся с E800 (HL=0E800h). Далее
; передача правления на 0E800h, где к этому моменту лежит следующая
; ступень (boot2.1). Попытки: настройка и чтение по 6; при исчерпании
; - "Loading error !" средствами BIOS RAMFOS основной страницы (0C818h
; - печать строки, 0C81Bh - ввод кода клавиши).
;----------------------------------------------------------------------
                  ORG   0E420h

                  CALL  C4E ;стереть экран

;FdcSetup - настройка ВГ93: сторона 2, привод A, SEEK на дорожку 1; после
;команды проверка статуса (маска 10h - ошибка SEEK), неудача - RetrySetup.
FdcSetup:         MVI   A,04h
                  STA   drvLatch   ;привод A и отключение SIDE2-MOTOR
                  MVI   A,01h
                  STA   sidLatch   ;вторая сторона диска
                  STA   fdcData    ;и первая дорожка
                  MVI   A,1Ch
                  CALL  SendCom    ;команда SEEK
                  CALL  WaitCom
                  LDA   fdcCSR
                  ANI   10h
                  JNZ   RetrySetup ;ошибка установки на дорожку
;LoadBoot21 - чтение записи загрузчика boot2.1:
;сектор 5h, команда 84h, буфер HL=0E800h;
LoadBoot21:       MVI   A,05h
                  STA   fdcSec    ;пятый сектор
                  LXI   B,fdcData ;BC -> порт данных ВГ93
                  LXI   D,1024d   ;длина потока - 1024 байта
                  LXI   H,Boot21  ;буфер следующей ступени (boot2.1)
                  MVI   A,84h
                  CALL  SendCom   ;команда чтения
;loadLoop - поток записи: строб cpuHold, байт fdcData -> [HL].
loadLoop:         STA   cpuHold
                  LDAX  B
                  MOV   M,A
                  INX   H
                  DCX   D
                  MOV   A,D
                  ORA   E
                  JNZ   loadLoop
                  CALL  WaitCom
                  LDA   fdcCSR
                  ANI   18h
                  JNZ   RetryLoad ;ошибка чтения
                  JMP   Boot21    ;управление - следующей ступени boot2.1

;SendComm - выдать команду (A) и дождаться взведения BUSY (бит 0 статуса);
SendCom:          STA   fdcCSR
waitBUSY:         LDA   fdcCSR
                  RRC
                  JNC   waitBUSY
                  RET

;WaitCom - дождаться окончания команды (BUSY=0).
WaitCom:          LDA   fdcCSR
                  RRC
                  JC    WaitCom
                  RET

;RetrySetup - сбой настройки: попытка-- (setupCnt);
;при исчерпании - Quit, иначе RESTORE (команда 0) и повтор настройки.
RetrySetup:       LDA   setupCnt
                  DCR   A
                  STA   setupCnt
                  JZ    Quit
                  XRA   A
                  CALL  SendCom
                  CALL  WaitCom
                  JMP   FdcSetup

;RetryLoad - сбой чтения: попытка-- (loadCnt);
;при исчерпании - Quit, иначе повтор чтения.
RetryLoad:        LDA   loadCnt
                  DCR   A
                  STA   loadCnt
                  JZ    Quit
                  JMP   LoadBoot21

;Quit - попытки исчерпаны: сообщение в RAMFOS, ожидание клавиши;
;ESC - выход в RAMFOS (RET), иная клавиша - очистка сообщения,
;восстановление счетчиков попыток:=6,6 и рестарт с настройки.
Quit:             LXI   H,loadErrMsg
                  CALL  C18
keyPressWaitLoop: CALL  C1B
                  CPI   0FFh
                  JZ    keyPressWaitLoop
                  CPI   1Bh
                  JZ    T00   ;ESC - выйти в RAMFOS
                  LXI   H,clearErrMsg
                  CALL  C18
                  MVI   A,06h ;восстановление счетчиков попыток
                  STA   setupCnt
                  MVI   A,06h
                  STA   loadCnt
                  JMP   FdcSetup

loadErrMsg:       DB    7h,8Ah,1Bh,59h,2Bh,37h,' Loading error ! ',8Ah,0h
clearErrMsg:      DB    1Bh,59h,2Bh,37h,'                 ',0h

setupCnt:         DB    6h ;остаток попыток настройки
loadCnt:          DB    6h ;остаток попыток чтения

;Адрес размещения boot2.1
Boot21:           EQU   0E800h

;Функции BIOS RAMFOS
;HL-вывод строки символов на экран, до нулевого байта (не изм. DE, BC)
C18:              EQU   0C818h
;Ввод кода нажатой клавиши: A = код, иначе - FFh (не из.  HL, DE, BC)
C1B:              EQU   C81Bh
;Полное стирание экрана (не изм. HL, DE, BC, AF)
C4E:              EQU   0C84Eh

;Функции RAMFOS
;Инициализация RAMFOS
T00               EQU   0F800h

;Порты контроллера НГМД (ВГ93):
fdcCSR:           EQU   0FFE8h ;команда/статус ВГ93
fdcTrk:           EQU   0FFE9h ;регистр дорожки
fdcSec:           EQU   0FFEAh ;регистр сектора
fdcData:          EQU   0FFEBh ;регистр данных

;Дополнительные порты контроллера НГМД:
cpuHold:          EQU   0FFF0h
denLatch:         EQU   0FFF1h
sidLatch:         EQU   0FFF2h ;защёлка стороны (бит 0)
drvLatch:         EQU   0FFF3h