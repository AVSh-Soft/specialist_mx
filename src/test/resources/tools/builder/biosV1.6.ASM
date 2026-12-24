
           ORG   0DA00h ; -Bios CP/M for Specialist_MX  *Shevtsov (AVSh)*

           JMP   coldboot ;    -Boot
wboot:     JMP   warmboot ;    -WBoot
           JMP   const    ;    -Const
           JMP   conin    ;    -Conin
           JMP   conout   ;    -Conout
           JMP   list     ;    -List
           JMP   punch    ;    -Punch
           JMP   reader   ;    -Reader
           JMP   home     ;    -Home
           JMP   seldsk   ;    -Seldsk
           JMP   settrk   ;    -Settrk
           JMP   setsec   ;    -Setsec
           JMP   setdma   ;    -Setdma
           JMP   read     ;    -Read
           JMP   write    ;    -Write
           JMP   listst   ;    -Listst
           JMP   sectran  ;    -Sectran

;DPH дисков A..D по 16 байтов (формат BDOS CP/M): таблица
;трансляции xlttbl (общая), три резервных слова, буфер каталога sysbuf,
;рабочий DPB (dpbA/dpbB/dpbC/dpbD), CSV (csva..csvd) и ALV (alva..alvd).
;Указатели постоянны, содержимое рабочего DPB переписывается при
;логине из системного блока дорожки каталога (logok).
dphtab:    DW    xlttbl
           DW    0h,0h,0h
           DW    sysbuf
           DW    dpbA
           DW    csva
           DW    alva

           DW    xlttbl
           DW    0h,0h,0h
           DW    sysbuf
           DW    dpbB
           DW    csvb
           DW    alvb

           DW    xlttbl
           DW    0h,0h,0h
           DW    sysbuf
           DW    dpbC
           DW    csvc
           DW    alvc

           DW    xlttbl
           DW    0h,0h,0h
           DW    sysbuf
           DW    dpbD
           DW    csvd
           DW    alvd

;Дескриптор привода (18h байтов на диск A,B,C,D):
;[1-2] 50h,50h - пара сравнения в seekcmd (равные половины - seek пропускается);
;[3] 00h - флаги команды (младшие 2 бита OR-ятся к коду команды);
;[4] 05h - физических секторов на сторону; [5] 01h - биты шага;
;[6] 03h - log2 записей 128Б на физический сектор;
;[7] 00h - последняя выданная позиция seek (идемпотентность seekcmd);
;[8] селектор 10h..13h для drvsel; низкие 2 бита - номер диска для dlogin.
           DB    50h,50h,0h,5h,1h,3h,0h,10h
logA:      DB    0h ;Флаг логина диска A (00 - инициализация при первом SELECT)
;DPB (обновляется при логине данными системного блока диска):
;SPT=0028h, BSH=4, BLM=0Fh, EXM=00, DSM=0184h, DRM=7Fh, далее два
;служебных слова, OFF=0004h.
dpbA:      DB    28h,0h,4h,0Fh,0h,84h,1h,7Fh,0h
           DB    0C0h,0h,20h,0h,4h,0h

           DB    50h,50h,0h,5h,1h,3h,0h,11h
logB:      DB    0h ;Флаг логина диска B (00 - инициализация при первом SELECT)
dpbB:      DB    28h,0h,4h,0Fh,0h,84h,1h,7Fh,0h
           DB    0C0h,0h,20h,0h,4h,0h

           DB    50h,50h,0h,5h,1h,3h,0h,12h
logC:      DB    0h ;Флаг логина диска C (00 - инициализация при первом SELECT)
dpbC:      DB    28h,0h,4h,0Fh,0h,84h,1h,7Fh,0h
           DB    0C0h,0h,20h,0h,4h,0h

           DB    50h,50h,0h,5h,1h,3h,0h,13h
logD:      DB    0h ;Флаг логина диска D (00 - инициализация при первом SELECT)
dpbD:      DB    28h,0h,4h,0Fh,0h,84h,1h,7Fh,0h
           DB    0C0h,0h,20h,0h,4h,0h

           DB    'Copyright (C) 1995, A.V.Shevtsov Apsheronsk'

banner:    DB    1Fh,0Ah,8Ah
           DB    '  56k  CP/M-80  V2.2  ',8Ah,0Dh,0Ah
           DB    '----- Bios V1.06 -----',0Dh,0Ah
           DB    ' Designed by Shevtsov ',0Dh,0Ah
           DB    '       *AVSh*       ',0Dh,0Ah,0h

home:      MVI   C,0h
settrk:    MOV   A,C
           STA   curtrk
           RET

;SELECT диска (номер в C): номера 0..3 дают свой DPH, при первом
;выборе выполняется логин dlogin. Из DPH+0Ah читается адрес DPB; перед
;DPB лежат флаг логина и селектор привода - их адрес уходит в dscptr,
;все обращения к дескриптору идут относительно dscptr.
seldsk:    MOV   A,C
           STA   curdsk
           CPI   4h
           JNC   selfail
           MOV   L,A
           MVI   H,0h
           DAD   H
           DAD   H
           DAD   H
           DAD   H
           LXI   D,dphtab
           DAD   D
           PUSH  H
           LXI   B,0Ah
           DAD   B
           MOV   A,M
           INX   H
           MOV   H,M
           MOV   L,A
           DCX   H
           MOV   B,M
           DCX   H
           MOV   A,M
           CALL  drvsel
           SHLD  dscptr
           INR   B
           CNZ   dlogin
           POP   H
           RZ    ;Успех: HL - адрес DPH (Z взведён в logok)
;Отказ выбора: провал в selfail - HL=0 и сброс ячейки текущего диска (0004h),
;по HL=0 BDOS даёт "Select fail". Достигается и при номере диска вне 0..3.
;Сброс dirty - страховка: живой отказ логина идёт через dlogin, который первым
;делом зовёт flush, а тот снимает dirty на входе. Здесь окно снимается для пути
;"привод вне 0..3" и прямых вызовов seldsk - иначе пережившее отказ окно следующий
;удачный flush дописал бы на другой носитель (датчика смены диска в машине нет).
;Возврат прежний: STA не меняет ни A=0, ни HL=0.
selfail:   XRA   A
           MOV   H,A
           MOV   L,A
           STA   adrcurdrv
           STA   dirty
           RET

setsec:    MOV   A,C
           STA   currec
           RET

;Логин диска: сброс кэша отложенной записи (flush), чтение первого
;сектора системной дорожки в cache. При ошибке - повтор с +40h к
;селектору: по drvsel это бит 6, то есть переход в одинарную плотность
;(порт FFF1), а не выбор второй стороны (бит 4, порт FFF2). Проверка
;КС системного блока - sumloop, при успехе - logok.
dlogin:    PUSH  H
           CALL  flush
           POP   H
           SHLD  dscptr
           PUSH  H
           MOV   A,M
           ANI   3Fh
           STA   selcopy
           STA   cursel
           XRA   A
           STA   winbeg
           INR   A
           STA   winrec
           MOV   A,M
;Восстановительная серия (5 x Restore) - по одному разу на диск за
;включение (метка в restflag); изъято исключение для диска A.
           ANI   03h
           CALL  drvsel
           LXI   H,restflag
           MOV   C,A
           MVI   B,0h
           DAD   B
           MOV   A,M
           MVI   M,0FFh
           ORA   A
           JNZ   logcont
           CALL  forceint
           MVI   B,5h
restser:   MVI   A,4Bh
           CALL  fdccmd
           DCR   B
           JNZ   restser
logcont:   LXI   H,dscptr
           CALL  seekcmd
           LXI   H,cache
           CALL  rdsect
           JZ    logwin
           LDA   cursel
           ADI   40h
           STA   selcopy
           STA   cursel
           CALL  drvsel
           CALL  forceint
           LXI   H,cache
           CALL  rdsect
           JNZ   logfail
;windsk берётся из дескриптора (selcopy): его база 10h..13h, поэтому сразу после логина
;он не равен curdsk и первое чтение записи промахивается по окну. Правка 'LDA curdsk'
;проверялась живым прогоном 2026-12-10 (дампы состояния и счётчик вызовов fillwin):
;число перевыборок окна совпало с оригиналом и на старте, и при переключении дисков,
;поэтому оставлен оригинальный адрес - менять нечего.
logwin:    LDA   selcopy
           STA   windsk
           XRA   A
           STA   winsav
           INR   A
           STA   winsav+1h
;Контрольная сумма системного блока: 66h + сумма байтов 0..30 == байт 31.
;CSV BDOS ведёт, но ни с чем не сверяет (замерено дампами памяти 2026-12-16):
;байт N вектора = сумма mod 100h четырёх записей каталога группы N; пересчёт на логине
;dlogin и при записи в каталог. Шаг 20h = (DRM+1)/8 слов при DRM=7Fh. Защите от подмены
;диска верить нельзя: вне логина ALV и CSV не пересчитываются, DIR на подменённом
;диске каталог не перечитывает, а SAVE пишет на новый диск каталог прежнего из буфера.
;Сменив носитель, нужен тёплый старт (CTRL-C) или сброс - только он строит ALV и CSV
;по каталогу нового диска.
           LXI   H,cache
           MVI   A,66h
           MVI   B,1Fh
sumloop:   ADD   M
           INX   H
           DCR   B
           JNZ   sumloop
           CMP   M
           JZ    logok
logfail:   POP   D
           MVI   A,1h
           ORA   A
           RET

;Логин принят: флаг логина := FF, метка логина - бит 4 селектора;
;рабочий DPB переписывается 15 байтами DPB системного блока
;(sysdpb = cache+10h), затем из байтов 0Ah/0Bh собираются параметры
;окна кэша отложенной записи.
logok:     POP   H
           PUSH  H
           LDA   cursel
           ORI   10h
;Бит 6 (одинарная плотность, её dlogin добирает на второй попытке) в дескриптор
;не пишется: плотность задаёт очередной drvsel, а оставленный бит расходился бы с
;защёлкой FFF1. Маска 3Fh сохраняет флаг логина (бит 4).
           ANI   3Fh
           MOV   M,A
           INX   H
           MVI   M,0FFh
           INX   H
           LXI   D,sysdpb
           LXI   B,0Fh
           CALL  movblk
           POP   D
           XRA   A
           DCX   D
           STAX  D
           DCX   D
           LXI   H,sysparm
           MOV   A,M
           STAX  D
           DCX   D
           INX   H
           MOV   A,M
           STAX  D
           MOV   C,A
           INR   C
           MVI   A,80h
maskcalc:  RLC
           DCR   C
           JNZ   maskcalc
           STA   reclimit
           DCX   D
           INX   H
           MOV   A,M
           STAX  D
           DCX   D
           DCX   D
           INX   H
           INX   H
           MOV   A,M
           STAX  D
           XRA   A
           RET

flush:     LDA   dirty
           ORA   A
           RZ
           XRA   A
           STA   dirty
           LHLD  windsc
           SHLD  dscptr
           LHLD  winsav
           SHLD  winpos
           CALL  winmath
           XRA   A
           STA   reccount
           LXI   H,cache
           SHLD  winptr
flushlp:   LXI   H,dscptr
           CALL  seekcmd
;Отказ записи прерывает сброс сразу: код уже в dskerr, а продолжение
;перебора окна потеряло бы его - следующий удачный phywr записал бы туда 0.
flushby:   LHLD  winptr
           CALL  phywr
           RNZ
           XCHG
           SHLD  winptr
           LXI   H,reccount
           LDA   recstep
           ADD   M
           MOV   M,A
           LDA   reclimit
           CMP   M
           RZ
           RM
           LDA   winptr+1h
           CPI   0EFh
           JC    flushnx
           JMP   winderr

flushnx:   LXI   H,winrec
           MOV   A,M
           INR   M
           LHLD  dscptr
           LXI   D,0FFFCh
           DAD   D
           CMP   M
           JNC   flushtr
           INR   A
           STA   fdcsec
           JMP   flushby

;Сброс кэша переходил через дорожку без границы вовсе: за последним
;цилиндром ВГ93 клампит дорожку, и остаток окна дописался бы поверх него.
flushtr:   LDA   winpos
           INR   A
           STA   winpos
           MVI   A,01h
           STA   winpos+1h
           CALL  winmath
           LHLD  dscptr
           LXI   D,0FFFAh
           DAD   D
           LDA   winbeg
           CMP   M
           JP    winderr
           JMP   flushlp

;Позиционирование и команда ВГ93 по дескриптору [dscptr]: равные
;половины пары сравнения делают повторный seek холостым, низшие
;2 бита флагов дескриптора OR-ятся к коду команды.
seekcmd:   MOV   E,M
           INX   H
           MOV   D,M
           INX   H
           CALL  forceint
           MOV   A,M
           STA   cursel
           CALL  drvsel
           DCX   D
           INX   H
           MOV   A,M
           ORA   A
           MOV   C,A
           INX   H
           MOV   A,M
           STA   fdcsec
           JZ    sekidle
           LDAX  D
           STA   fdctrk
           PUSH  D
           XCHG
           LXI   D,0FFFBh
           DAD   D
           MOV   A,M
           DCX   H
           CMP   M
           JZ    sekcmp
           MOV   A,C
           ORA   A
           RAL
           MOV   C,A
sekcmp:    POP   D
           LDAX  D
           CMP   C
           RZ
           MOV   A,C
           STA   fdcdata
           MVI   C,1Ch
           JNZ   sekgo
sekidle:   MOV   A,C
           MVI   C,0Ch
sekgo:     STAX  D
           DCX   D
           DCX   D
           DCX   D
           DCX   D
           LDAX  D
           ANI   03h
           ORA   C
           JMP   fdccmd

winmath:   LHLD  dscptr
           MOV   A,M
           STA   selcopy
           DCX   H
           DCX   H
           MOV   B,M
           MVI   C,0FFh
           LDA   winpos+1h
           DCR   A
           INR   B
           MOV   D,A
           MOV   E,A
mathlp:    DCR   B
           JZ    mathend
           ORA   A
           MOV   A,E
           RAR
           MOV   E,A
           MOV   A,C
           ADD   A
           MOV   C,A
           JMP   mathlp

mathend:   MOV   A,C
           ANA   D
           INR   A
           STA   recps
           MOV   A,C
           CMA
           INR   A
           STA   recstep
           DCX   H
           MOV   D,M
           ORA   A
           DCR   D
           LDA   winpos
           JNZ   mathedge
           RAR
mathedge:  STA   winbeg
           CC    clrlogin
           DCR   D
           JNZ   mathexit
           DCX   H
           MOV   A,E
           SUB   M
           JC    mathexit
           MOV   E,A
           CALL  clrlogin
mathexit:  MOV   A,E
           INR   A
           STA   winrec
           RET

clrlogin:  LDA   selcopy
           ANI   0EFh
           STA   selcopy
           RET

rdretry:   MVI   B,5h
rdrlp:     PUSH  B
           CALL  rdsect
           POP   B
           RZ
           DCR   B
           JNZ   rdrlp
           DCR   B
           RET

rdsect:    CALL  dready
           RNZ
           PUSH  H
           CALL  phyrd
           XCHG
rdexit:    POP   H
           LDA   fdccsr
           ANI   0DDh
           STA   dskerr
           RET

;Чтение физического сектора (400h): команда 80h; каждый байт -
;строб порта ожидания FFF0 (аппаратный HOLD CPU до DRQ) и перенос
;из регистра данных ВГ93 (fdctrk) в память по HL.
phyrd:     DI
           LXI   B,fdcdata
           LXI   D,400h
           MVI   A,80h
           CALL  fdcput
phyrdb:    STA   cpuhold
           LDAX  B
           MOV   M,A
           INX   H
           DCX   D
           MOV   A,D
           ORA   E
           JNZ   phyrdb
           CALL  wtbusy
           RET

;Запись физического сектора (400h): команда 0A4h; начало потока ждёт
;взведения BUSY (бит 0 статуса fdccsr), на каждый байт - строб FFF0 и
;перенос из памяти по HL в fdctrk.
phywr:     CALL  dready
           RNZ
           DI
           PUSH  H
           LXI   B,fdcdata
           LXI   D,400h
           MVI   A,0A4h
           STA   fdccsr
bsygo:     LDA   fdccsr
           RRC
           JNC   bsygo
phywrb:    STA   cpuhold
           MOV   A,M
           STAX  B
           INX   H
           DCX   D
           MOV   A,D
           ORA   E
           JNZ   phywrb
           CALL  wtbusy
           XCHG
           JMP   rdexit

;Готовность привода: при зависшем BUSY - Force Interrupt (forceint) и
;серия Restore (4Bh, 6Bh) с паузами и опросом по таймауту; при
;неуспехе dskerr := 80h. Возврат с Z=0 - отказ.
dready:    PUSH  H
           LDA   cursel
           CALL  drvsel
           LDA   fdccsr
           ANI   80h
           JZ    rdydone
           CALL  forceint
           MVI   A,4Bh
           CALL  fdccmd
           MVI   A,6Bh
           CALL  fdccmd
           LXI   H,0h
longdly:   DCX   H
           MOV   A,H
           ORA   L
           JNZ   longdly
busywt:    LDA   fdccsr
           ANI   80h
           JZ    rdydone
           DCX   H
           MOV   A,H
           ORA   L
           JNZ   busywt
           MVI   A,80h
           STA   dskerr
rdydone:   MOV   H,A
           MOV   A,H
           POP   H
           ORA   A
           RET

forceint:  MVI   A,0D0h
fdccmd:    CALL  fdcput
;Force Interrupt и любая команда ВГ93 по A: после записи команды - ожидание
;завершения. Провал сюда намеренный: ВГ93 отвергает запись команды во время
;BUSY, поэтому без ожидания следующая команда (вторая Restore из серии в
;dlogin, Seek перед чтением сектора) была бы отброшена и потерялась.
;Ожидание снятия BUSY (бит 0 статуса ВГ93; бит 1 - общий "индекс/DRQ", он
;тут ни при чём) с таймаутом 65536 итераций (счётчик BC); при истечении
;dskerr := 80h - зависший контроллер не должен крутить цикл вечно. BC
;вызывающего сохраняется: счётчики повтора (rdretry, restser) живут в B.
wtbusy:    PUSH  B
           LXI   B,0h
busylp:    LDA   fdccsr
           RRC
           JNC   busydne
           DCX   B
           MOV   A,B
           ORA   C
           JNZ   busylp
           MVI   A,80h
           STA   dskerr
busydne:   POP   B
           RET

fdcput:    STA   fdccsr
           MVI   A,0Ah
shortdly:  DCR   A
           JNZ   shortdly
           RET

prtstr:    MOV   A,M
           ORA   A
           RZ
           MOV   C,A
           CALL  conout
           INX   H
           JMP   prtstr

movc:      MVI   B,0h
movblk:    MOV   A,B
           ORA   C
           RZ
           LDAX  D
           MOV   M,A
           INX   H
           INX   D
           DCX   B
           JMP   movblk

;READ CP/M-записи: при взведённом отказе (dskerr) - сброс кэша и
;пересборка окна; иначе поиск окна (findrec): попадание (Z) - копия
;128 байтов из кэша по DMA-адресу (cp128), промах - сброс отложенной
;записи (flush), заполнение окна двумя секторами (fillwin) и повтор.
;Отказ fillwin - ошибка вызова: без проверки read крутил бы перевыборку окна
;бесконечно (недоступная дорожка или сектор дают промах при тех же curtrk).
read:      LDA   dskerr
           ORA   A
           JNZ   rdreload
rdagain:   LXI   H,windsk
           CALL  findrec
           JZ    cp128
rdreload:  LHLD  dscptr
           PUSH  H
           CALL  flush
           POP   H
           SHLD  dscptr
           CALL  fillwin
           RNZ
           JMP   rdagain

cp128:     LXI   H,cache
           RAR
           MOV   B,A
           MVI   A,0h
           RAR
           MOV   C,A
           DAD   B
           XCHG
           LHLD  curdma
           MVI   A,40h
           CALL  cpwords
           LDA   dskerr
           ORA   A
           RET

;Общий отказ окна кэша: код в dskerr, A ненулевое - вызывающий (read/write)
;отдаёт это BDOS как ошибку. ORA A обязателен: входы идут после CPI/CMP, которые
;при равенстве оставляют Z, и отказ выглядел бы успехом.
winderr:   MVI   A,0FFh
           STA   dskerr
           ORA   A
           RET

fillwin:   LDA   curtrk
           STA   winsav
           STA   winpos
           LDA   currec
           STA   winpos+1h
           LDA   curdsk
           STA   windsk
           CALL  winmath
           LDA   recps
           STA   winsav+1h
           XRA   A
           STA   reclimit
           LXI   H,cache
           SHLD  winptr
fillout:   LXI   H,dscptr
           CALL  seekcmd
fillin:    LHLD  winptr
           CALL  rdretry
           RNZ
           XCHG
           SHLD  winptr
           LXI   H,reclimit
           LDA   recstep
           ADD   M
;Окно собрано, когда reclimit дошёл ровно до 10h (два сектора по 8 записей):
;RP - успех со взведённым Z, его смотрит RNZ вызывающего, поэтому recstep обязан
;доводить сумму до 10h без перелёта.
           MOV   M,A
           CPI   10h
           RP
           LDA   winptr+1h
           CPI   0EFh
           JC    fillnx
           JMP   winderr

fillnx:    LXI   H,winrec
           MOV   A,M
           INR   M
           LHLD  dscptr
           LXI   D,0FFFCh
           DAD   D
           CMP   M
           JNC   filltr
           INR   A
           STA   fdcsec
           JMP   fillin

filltr:    LDA   winpos
           INR   A
           STA   winpos
           MVI   A,01h
           STA   winpos+1h
           CALL  winmath
           LHLD  dscptr
           LXI   D,0FFFAh
           DAD   D
           LDA   winbeg
           CMP   M
;Окно ушло за записями последнего цилиндра: отказ с кодом, иначе read
;повторял бы перевыборку окна до бесконечности.
           JP    winderr
           JMP   fillout

;Поиск записи в окне кэша: диск, дорожка, позиция записи.
;Попадание - Z и номер записи в A, промах - NZ.
findrec:   LDA   curdsk
           CMP   M
           RNZ
           INX   H
           LDA   curtrk
           SUB   M
           RC
           INX   H
           MOV   E,M
           INX   H
           MOV   D,M
           LHLD  dscptr
           INX   H
           INX   H
           JZ    findalt
           DCR   A
           RNZ
           LDA   currec
           ADD   M
findcmp:   SUB   E
           MOV   E,A
           MOV   A,D
           DCR   A
           CMP   E
           RC
           XRA   A
           MOV   A,E
           RET

findalt:   LDA   currec
           CMP   E
           RC
           JMP   findcmp

cpwords:   ORA   A
           RZ
           PUSH  H
           LXI   H,2h
           DAD   SP
           SHLD  spsave
           XCHG
           POP   D
           SPHL
           XCHG
cpwloop:   POP   D
           MOV   M,E
           INX   H
           MOV   M,D
           INX   H
           DCR   A
           JNZ   cpwloop
           LHLD  spsave
           SPHL
           RET

;WRITE CP/M-записи: окно ищется поиском (findrec); попадание и промах
;сходятся на копию 128 байтов из DMA в кэш (wraddr/wrcopy, признак
;изменённости dirty := FF). Немедленный сброс кэша на диск (flush) -
;только для записи типа 1 (каталог). Отказ fillwin - ошибка вызова, как в read.
write:     MOV   A,C
           STA   rectype
wragain:   LXI   H,windsk
           CALL  findrec
           JZ    wrtail
           LHLD  dscptr
           PUSH  H
           CALL  flush
           POP   H
           SHLD  windsc
           SHLD  dscptr
           CALL  fillwin
           RNZ
           JMP   wragain

wrtail:    CALL  wraddr
           LDA   rectype
           DCR   A
           CZ    flush
           LDA   dskerr
           ORA   A
           RET

wraddr:    RAR
           MOV   B,A
           MVI   A,0h
           RAR
           MOV   C,A
           LXI   H,cache
           DAD   B
           XCHG
           MOV   A,D
           CPI   0EFh
           JC    wrcopy
           MVI   A,0FFh
           STA   dskerr
           RET

wrcopy:    MVI   A,0FFh
           STA   dirty
           LHLD  dscptr
           SHLD  windsc
           LHLD  curdma
           XCHG
           MVI   A,40h
           CALL  cpwords
           RET

;Холодный старт: SP=80h, сброс переменных (initvar), установка
;трамплина обмена страниц (xtramp в 0FFC0h), начальная
;настройка таймера ВИ53 (управление в FFEF, счётчики в
;FFEC..FFEE) и печать баннера banner.
coldboot:  DI
           LXI   SP,80h
           CALL  initvar
           XRA   A
           STA   ldtries
           STA   adriobyte          ;3h - сброс IOBYTE только здесь, см. initvar
           STA   adrcurdrv          ;4h
           LXI   H,xtramp
           LXI   D,xpage            ;0FFC0h
           MVI   B,xtrampend-xtramp ;было 0Fh при теле в 13 байтов
cptramp:   MOV   A,M
           STAX  D
           INX   H
           INX   D
           DCR   B
           JNZ   cptramp
           LXI   H,pitctl
           MVI   M,36h
           MVI   M,76h
           MVI   M,90h
           DCX   H                  ;pit2
           MVI   M,20h
           DCX   H                  ;pit1
           MVI   M,20h
           MVI   M,4Eh
           DCX   H                  ;pit0
           MVI   M,0E8h
           MVI   M,3h
           LXI   H,banner
           CALL  prtstr
;Тёплый старт: сброс переменных (initvar), логин диска A и перекачка
;записей системы в C400h (число и начальная запись - константы
;ниже), завершение - sysgo.
warmboot:  DI
           LXI   SP,80h
           CALL  initvar
           MVI   C,0h
           CALL  seldsk
           CALL  home
           MVI   B,2Ch ;Число записей системы; синхронно с boot2 и генератором SGcpm
           MVI   C,0h
           MVI   D,3h  ;Начальная запись стороны 0 (как первый SEK:=3 в boot2)

           LXI   H,osentry ;0C400h
sysload:   MOV   A,D
           STA   currec
           SHLD  curdma
           PUSH  D
           PUSH  B
           PUSH  H
           CALL  read
           ORA   A
           POP   H
           LXI   D,80h
           DAD   D
           POP   B
           POP   D
           ORA   A
           JNZ   ldfail
           DCR   B
           JZ    sysgo
           INR   D
           LDA   dpbA
           CMP   D
           JNC   sysload
           MVI   D,1h
           INR   C
           CALL  settrk
           JMP   sysload

;Отказ чтения системной области: прежний JNZ warmboot давал бесконечный тёплый
;рестарт - баннер и перечитывание по кругу без сообщения о причине. До трёх попыток
;печатается сообщение и делается тёплый старт (диск мог ещё не разогнаться), затем
;останов. Initvar счётчик ldtries не обнуляет - иначе тот же тёплый старт обнулил бы
;счёт; сброс в coldboot и в sysgo.
ldfail:    LDA   ldtries
           INR   A
           STA   ldtries
           CPI   04h
           JNC   ldstop
           LXI   H,msgboot
           CALL  prtstr
           JMP   warmboot
ldstop:    LXI   H,msgbootf
           CALL  prtstr
;Печать один раз, далее переход на себя: prtstr внутри цикла забивал экран
;повторами. HLT не делается - в этом эмуляторе он открывает окно отладчика.
ldhalt:    JMP   ldhalt
msgboot:   DB    0Dh,0Ah,'CP/M load error - retry',0Dh,0Ah,0h
msgbootf:  DB    0Dh,0Ah,'CP/M load failed - halted',0Dh,0Ah,0h

;Система прочитана: векторы страницы 0 (0000h - тёплый вход,
;0005h - вход BDOS, 0001h/0006h - их адреса), DMA по умолчанию
;0080h (setdma) и подготовка автозапуска SUBMIT PROFILE (chkfile).
sysgo:     XRA   A
           STA   ldtries
           MVI   A,0C3h
           STA   vecboot   ;0h
           STA   vecbdos   ;5h
           LXI   H,wboot   ;0DA03h
           SHLD  adrvec1   ;1h
           LXI   H,bdosret ;0CC06h
           SHLD  adrvec6   ;6h
           LXI   B,80h
           CALL  setdma
           LXI   H,autoflg
           MOV   A,M
           ORA   A
           JNZ   gocpm
           MVI   M,0FFh
           MVI   A,01h     ;опрос нажатия клавиш через Cursor (код операции 1)
           STA   xopcode
           CALL  curscall
           LDA   xdata
           ORA   A
           JNZ   gocpm     ;клавиша нажата, сразу уходим в CP/M
           MVI   C,0Dh     ;иначе выполняем автозапуск, если он есть
           CALL  vecbdos   ;5h
           LXI   D,fcbprof
           CALL  chkfile
           LXI   D,fcbsubm
           CALL  chkfile
           LXI   H,ccpcmd  ;0C407h
           LXI   D,subcmd
           MVI   C,10h
           CALL  movc
gocpm:     LDA   adrcurdrv ;4h
           MOV   C,A
           JMP   gosys

;Проверка файла по имени из DE (FCB на 5Ch, поиск BDOS C=11h):
;нет файла - уход на gocpm без настройки автозапуска, есть - возврат.
chkfile:   LXI   H,5Ch
           PUSH  H
           MVI   C,0Dh
           CALL  movc
           POP   D
           MVI   C,11h
           CALL  vecbdos ;5h
           INR   A
           RNZ
           JMP   gocpm

setdma:    MOV   L,C
           MOV   H,B
           SHLD  curdma
           RET

;Сброс переменных: флаги логина всех дисков (logA, logB..logD) обнуляются -
;при следующем SELECT будет пере-логин.
;IOBYTE (0003h) здесь не трогается: процедуру вызывает и warmboot, а на warmboot
;через нулевую страницу уходит каждое завершение программы (функция 0 и CTRL-C).
;По CP/M 2.2 IOBYTE переживает тёплый старт, обнуляет его только холодный.
initvar:   XRA   A
           STA   logA
           STA   logB
           STA   logC
           STA   logD
           RET

;LISTST: опрос готовности принтера (prnin бит 6) с таймаутом
;(счётчик B); результат в prnstat (инверсия).
listst:    MVI   A,90h
           STA   prncfg
           XRA   A
           STA   prnstb
           MVI   B,0FFh
prnwait:   LDA   prnin
           ANI   40h
           JZ    prnexit
           DCR   B
           JNZ   prnwait
           MVI   A,0FFh
prnexit:   CMA
           STA   prnstat
           RET

reader:    MVI   A,1Ah
punch:     RET

curtog:    PUSH  H
           CALL  cursop
           LXI   H,curvis
           MVI   A,0FFh
           XRA   M
           MOV   M,A
           POP   H
           RET

contick:   DCX   B
           MOV   A,B
           ORA   C
           JNZ   const
           CALL  curtog
           LXI   B,200h
;CONST: 0 - символа нет, 0FFh - есть (контракт CP/M 2.2). Признак readiness
;берётся опросом Cursor, а сам символ при этом забирается в кольцо kbbuf,
;следующий CONIN берёт его оттуда - предвыбор ввода, а не потеря.
const:     LDA   waitkey
           ORA   A
           JNZ   conget
           LDA   curvis
           ORA   A
           JNZ   conpoll
           PUSH  H
           LXI   H,blinkct
           DCR   M
           CZ    curtog
           POP   H
conpoll:   MVI   A,1h    ;опрос нажатия клавиш через Cursor (код операции 1)
           STA   xopcode
           CALL  curscall
           LDA   xdata
           ORA   A
           JNZ   conget  ;клавиша нажата
           LDA   kbcount
           ORA   A
           RZ
           MVI   A,0FFh  ; не ~kbcount: сравнивающий с FFh должен пройти
           RET

conget:    MVI   A,2h    ;код клавиши через Cursor (код операции 2)
           STA   xopcode
           CALL  curscall
           LDA   xdata
           INR   A
           JNZ   kbdelay
rptmiss:   INR   A
           STA   rptcount
           DCR   A
           RET

kbdelay:   PUSH  B
           PUSH  H
           LXI   H,retstub
           PUSH  H
           DCR   A
           MOV   B,A
           LXI   H,rptcount
           MOV   C,M
           XRA   A
dlyloop:   DCR   A
           JNZ   dlyloop
           MVI   A,2h    ;код клавиши через Cursor (код операции 2)
           STA   xopcode
           CALL  curscall
           LDA   xdata
           CMP   B
           MVI   A,0h
           JNZ   rptmiss
           DCR   C
           JNZ   dlyloop
           DCR   M
           MVI   M,40h
           JZ    buffull
           MVI   M,2h
buffull:   LDA   kbcount
           CPI   10h
           JNZ   kbstore
           PUSH  PSW
           MVI   A,4h
           CALL  beep
           POP   PSW
           MVI   A,0FFh
           RET

beep:      PUSH  H
           JMP   tone

kbstore:   PUSH  B
           CALL  ruslat
           POP   PSW
           CPI   0FEh
           JZ    speckeys
           CPI   1Fh
           JZ    speckeys
           LHLD  kbtail
           MOV   M,B
           INX   H
           SHLD  kbtail
           LXI   H,kbcount
           INR   M
           MVI   A,0FFh
           RET

speckeys:  MOV   B,A
           LXI   H,sndcoef
           MOV   A,M
           CMA
           ANI   0Fh
           MOV   M,A
           LXI   H,kbdaux
           MOV   A,M
           CMA
           MOV   M,A
waitrel:   MVI   A,2h    ;код клавиши через Cursor (код операции 2)
           STA   xopcode
           CALL  curscall
           LDA   xdata
           CMP   B
           JZ    waitrel
           CALL  ruslat
           XRA   A
           JMP   rptmiss

retstub:   POP   H
           POP   B
           RET

conin:     PUSH  H
           PUSH  B
           LXI   H,waitkey
           MVI   M,0FFh
           CALL  curtog
           LXI   B,200h
           LDA   kbcount
           ORA   A
conloop:   CZ    contick
           ORA   A
           JZ    conloop
           MVI   M,0h
           LDA   kbcount
           LXI   H,kbbuf
kbshift:   MOV   B,M
           DCX   H
           MOV   M,B
           INX   H
           INX   H
           DCR   A
           JNZ   kbshift
           DCX   H
           SHLD  kbtail
           LXI   H,kbcount
           DCR   M
           POP   B
           POP   H
           LDA   kbchar
           CPI   40h
           RC
           PUSH  B
           MOV   C,A
           LDA   kbdaux
           ANI   20h
           XRA   C
           POP   B
           RET

;CONOUT: код операции (xopcode) и символ (xdata) уходят в Cursor
;через curscall; для управляющих символов (< 20h) предварительно
;вызывается cursop (код операции 3).
conout:    PUSH  H
           PUSH  PSW
           LXI   H,curvis
           MOV   A,M
           ORA   A
           JZ    coutgo
           XRA   A
           MOV   M,A
           MOV   A,C
           CPI   20h
           CC    cursop
coutgo:    PUSH  PSW
           XRA   A ; вывод символа на экран (код операции 0)
           STA   xopcode
           MOV   A,C
           STA   xdata
           POP   PSW
           CALL  curscall
           POP   PSW
           POP   H
           RET

;Обращение к Cursor для перестановки псевдокурсорса (код операции 3).
cursop:    PUSH  PSW
           MVI   A,3h
           STA   xopcode
           CALL  curscall
           POP   PSW
           RET

;LIST: символ в порт принтера (данные инвертируются, prnout),
;ожидание готовности по битам kbdreg/prnin, строб prnstb с задержкой.
list:      PUSH  PSW
           LDA   prnstat
           ORA   A
           CZ    listst
           ORA   A
           JZ    listexit
           MOV   A,C
           CMA
           STA   prnout
listwait:  LDA   kbdreg
           ANI   2h
           JZ    listexit
           LDA   prnin
           ANI   40h
           JNZ   listwait
           MVI   A,3h
           STA   prnstb
           NOP
           NOP
           NOP
           NOP
           NOP
           NOP
           NOP
           XRA   A
           STA   prnstb
listexit:  POP   PSW
           RET

;SECTRAN: байт из таблицы BC+DE (xlttbl - тождественная 01h..28h).
;DE = 0000h означает 'таблицы нет': по контракту CP/M 2.2 возвращаем тождественное
;отображение (HL = C). Без проверки прямой вызов из резидентной программы читал
;байт нулевой страницы по адресу BC и возвращал мусор вместо номера сектора.
sectran:   MOV   A,D
           ORA   E
           JZ    notran
           XCHG
           DAD   B
           MOV   L,M
           MVI   H,0h
           RET
notran:    MOV   L,C
           MVI   H,0h
           RET

;Выбор привода и стороны: FFF3 - физический привод (биты 1-2
;всегда 1 - так требуется доработкой контроллера, бит 0 - номер
;привода), FFF2 - сторона, FFF1 - плотность (D0 = 0 - двойная).
drvsel:    PUSH  PSW
           ORI   6h
           ANI   7h
           STA   drvlatch
           POP   PSW
           PUSH  PSW
           RRC
           RRC
           RRC
           RRC
           CMA
           STA   sidlatch
           POP   PSW
           PUSH  PSW
           RLC
           RLC
           STA   denlatch
           POP   PSW
           RET

;Переход в Cursor: DI, сохранение PSW/HL/BC/DE, прежний SP уносится
;в DE, новый стек - вершина области связи (xstack); вход через окно
;обмена 0FFC0h. Возврат - cursret (SP восстанавливается из DE).
curscall:  DI
           PUSH  PSW
           PUSH  H
           PUSH  B
           PUSH  D
           LXI   H,0h
           DAD   SP
           XCHG
           LXI   SP,xstack
           JMP   xpage

;Возврат из Cursor: восстановление SP и всех сохранённых регистров.
cursret:   XCHG
           SPHL
           POP   D
           POP   B
           POP   H
           POP   PSW
           RET

;Опрос РУС/LAT (ячейка rllatch): в окно обмена (xmini) собирается
;мини-код STAX D/MOV E,M/STAX B/RET, читающий байт; инверсия
;младшего полубайта при ненулевом sndcoef и переход на tone.
;Вынужденное решение из-за сложившегося контракта на Cursor.
ruslat:    DI
           PUSH  H
           PUSH  D
           PUSH  B
           LXI   D,pagereg
           LXI   B,pageres
           LHLD  firstdw
           SHLD  xmini
           LHLD  seconddw
           SHLD  xmini+2h
           LXI   H,rllatch
           XRA   A
           CALL  xmini
           MOV   A,E
           POP   B
           POP   D
           ORA   A
           LDA   sndcoef
           JZ    tone
           CMA
           ANI   0Fh
;Тон/пауза: в канал 0 ВИ53 (pit0) пишется пара 5h,A (16-битный
;делитель), канал 2 получает 6h, затем программная пауза 1480h
;декрементов HL. Общий хвост зуммера (buffull) и мигания курсора.
tone:      LXI   H,pit0
           MVI   M,5h
           MOV   M,A
           INX   H
           INX   H
           MVI   M,6h
           LXI   H,1480h
dlyhl:     DCX   H
           MOV   A,H
           ORA   L
           JNZ   dlyhl
           POP   H
           RET

gosys:     XRA   A
           STA   ldrcorr ;0D6FFh
           JMP   osentry ;0C400h

;Трамплин обмена страниц (копируется в xpage = 0FFC0h): код операции -
;в 0FFFC, вход в Cursor; при возврате - сброс 0FFFD и в cursret.
;Длина - xtrampend-xtramp, сейчас 13 байтов; предел 16, дальше нельзя:
;окно обмена занимает 32 байта (FFC0h..FFDFh), но под BIOS CP/M в нём
;выделено только 16 - с 0FFD0h данные или код других программ.
xtramp:    STA   pagereg; адрес вызова xpage = 0FFC0h
           JMP   cursor ; обращение в Cursor (0D400h)
           XRA   A      ; сюда возвращается Cursor (retvec) = 0FFC6h
           STA   pageres
           JMP   cursret
xtrampend:

;4-байтовая подпрограмма, размещаемая по адресу xmini = 0FFD0h.
;Вынужденное решение из-за сложившегося контракта на Cursor.
firstdw:   STAX  D
           MOV   E,M
seconddw:  STAX  B
           RET

;Таблица трансляции записей для SECTRAN: тождественная 01h..28h
;(40 записей на сторону).
xlttbl:    DB    01h,02h,03h,04h,05h,06h,07h,08h
           DB    09h,0Ah,0Bh,0Ch,0Dh,0Eh,0Fh,10h
           DB    11h,12h,13h,14h,15h,16h,17h,18h
           DB    19h,1Ah,1Bh,1Ch,1Dh,1Eh,1Fh,20h
           DB    21h,22h,23h,24h,25h,26h,27h,28h

sndcoef:   DB    5h ;Коэффициент звука
prnstat:   DB    0h ;Готовность принтера (инверсия, LISTST)
kbcount:   DB    0h
kbdaux:    DB    0h
curvis:    DB    0h
rptcount:  DB    0h
blinkct:   DB    0h
waitkey:   DB    0h
kbtail:    DW    kbbuf
spsave:    DW    0h
kbchar:    DB    0h
kbbuf:     DB    0h,0h,0h,0h,0h,0h,0h,0h ;Буфер клавиатуры
           DB    0h,0h,0h,0h,0h,0h,0h,0h
;Счётчик подряд идущих неудачных загрузок системы (ldfail); сброс - coldboot и sysgo.
ldtries:   DB    0h
autoflg:   DB    0h
fcbprof:   DB    0h,'PROFILE ???',0h
fcbsubm:   DB    0h,'SUBMIT  COM',0h
subcmd:    DB    0Eh,'SUBMIT PROFILE',0h

restflag:  DB    0h,0h,0h,0h
curtrk:    DB    0h    ;Текущая дорожка CP/M (HOME/SETTRK)
currec:    DB    1h    ;Текущая запись (SETSEC)
curdma:    DW    80h   ;Текущий DMA-адрес (SETDMA)
cursel:    DB    0h    ;Текущий селектор для drvsel/dready (привод/сторона)
rectype:   DB    0h    ;Тип записи (0 - обычная, 1 - каталог)
dirty:     DB    0h    ;Признак изменённого кэша отложенной записи
dskerr:    DB    0h
winptr:    DW    0h    ;Указатель текущего байта окна кэша
curdsk:    DB    1h    ;Номер выбранного диска
reccount:  DB    1h
dscptr:    DW    5314h ;Адрес дескриптора привода: селектор, флаг логина, DPB
selcopy:   DB    1h
winbeg:    DB    0h
winrec:    DB    0h
recps:     DB    0h
recstep:   DB    0h
winpos:    DW    101h  ;Позиция окна кэша: дорожка, запись
windsc:    DW    1226h ;Дескриптор окна с несброшенными изменениями
windsk:    DB    0h    ;Номер диска окна кэша (сверяется с curdsk в findrec)
winsav:    DW    0h
reclimit:  DB    0h

vecboot:   EQU   0h ;Вектор "горячего" старта CP/M.
adrvec1:   EQU   1h
adriobyte: EQU   3h
adrcurdrv: EQU   4h
vecbdos:   EQU   5h ;Вектор BDOS CP/M.
adrvec6:   EQU   6h

osentry:   EQU   0C400h ;Обращения к OC CP/M.
ccpcmd:    EQU   0C407h
bdosret:   EQU   0CC06h

rllatch:   EQU   0C62Dh ;Ячейка РУС/LAT: РУС - FFh, LAT - 00h.

xstack:    EQU   0D2FFh ;Вершина стека в 0 странице ОЗУ.
cursor:    EQU   0D400h ;Вектор в ПП Cursor.
ldrcorr:   EQU   0D6FFh ;Коррекция CP/M, из-за особенностей загрузчика RAMFOS (0 вместо 037h).

sysbuf:    EQU   reclimit+1h ;Буфер системного блока (32Б; контрольная сумма в sumloop: 66h+сумма[0..30]=[31])
alva:      EQU   sysbuf+80h  ;ALV диска A; требуется (DSM>>3)+1 = 49 байтов при DSM=184h
alvb:      EQU   alva+32h    ;ALV диска B; шаг 32h=50 байтов
alvc:      EQU   alvb+32h    ;ALV диска C
alvd:      EQU   alvc+32h    ;ALV диска D; запас шага - 1 байт: DSM>391 затрёт соседнюю ALV
csva:      EQU   alvd+32h    ;CSV диска A; требуется (DRM>>2)+1 = 32 байта при DRM=7Fh
csvb:      EQU   csva+20h    ;CSV диска B
csvc:      EQU   csvb+20h    ;CSV диска C
csvd:      EQU   csvc+20h    ;CSV диска D; шаг 20h ровно: DRM>131 затрёт соседний CSV
cache:     EQU   csvd+20h    ;Кэш отложенной записи: 2 слота по 400h (по физическому сектору)
sysparm:   EQU   cache+0Ah
sysdpb:    EQU   cache+10h

xpage:     EQU   0FFC0h ;Обмен между страницами.
xmini:     EQU   0FFD0h ;Для опроса РУС/LAT.
xopcode:   EQU   0FFDEh ;Код операции(0-3).
xdata:     EQU   0FFDFh ;Входные/выходные данные.

;Порты клавиатуры (580BB55A):
kbdreg:    EQU   0FFE1h
;Порты принтера (580BB55A):
prnin:     EQU   0FFE4h
prnout:    EQU   0FFE5h
prnstb:    EQU   0FFE6h
prncfg:    EQU   0FFE7h
;Порты контроллера НГМД (ВГ93):
fdccsr:    EQU   0FFE8h
fdctrk:    EQU   0FFE9h
fdcsec:    EQU   0FFEAh
fdcdata:   EQU   0FFEBh
;Порты таймера (580ВИ53):
pit0:      EQU   0FFECh
pit1:      EQU   0FFEDh
pit2:      EQU   0FFEEh
pitctl:    EQU   0FFEFh
;Дополнительные порты контроллера НГМД:
cpuhold:   EQU   0FFF0h
denlatch:  EQU   0FFF1h
sidlatch:  EQU   0FFF2h
drvlatch:  EQU   0FFF3h
;Порт выключения (закрытие) страниц RAM/ROM-дисков
pagereg:   EQU   0FFFCh
;Порт открытия страницы RAM-диска:
;бит D7=0, а битами D0...D2 задают номер страницы
pageres:   EQU   0FFFDh

           END
