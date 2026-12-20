;-----------------------------------------------------------------------------
; DSP3 v3.15 - экранный драйвер CP/M для "Специалиста MX": вывод VT52, режимы
; 64 и 80 символов, псевдокурсор. Сторонняя программа (AVSh, 1996).
;
; Исходник получен разбором авторских файлов CPM_DSP_v3.14 (KOI8-R, концы CR):
; склеены DSP main.TXT и DSP grap.TXT, убраны директивы включения вида #имя# и
; признак конца файла Ъ; локальные метки @@0/@@1 переименованы в bT0/bT1, а End
; в exit80 (END у нашего Asm8080 - директива). Переименование байтов кода не
; меняет. Оригиналы хранятся в _my/SPMX_java/sources/CPM_DSP_v3.14/ и не правятся.
;
; Номер 3.15 - наша сборка: поднят, чтобы в прогоне не путать с авторской 3.14.
; Отличия от оригинала (каждую правку принимает только живой прогон):
;   - удалена эхо-печать для МС6307 (блок eXq/Ini/Bat/bat/Sbt, ячейки rju/Rju,
;     строки и флаги признака): байты она выдавала в 0FFF4h и сверялась со
;     статусом 0FFF5h - это ВВ51 на резерве 0FFF4h..0FFF7h (в эмуляторе диапазон
;     не разведён), темп задавал таймер записями в 0FFECh/0FFEFh. Микросхемы нет ни
;     в эмуляторе, ни у пользователей машины. Ветвления по признаку эхо-печати
;     убраны из резидентного вызова (No1) и из переключателя 64/80 (use64, setVec80);
;     джамп hh7 и ячейка dDk остались - ими пользуется переключатель режимов.
;     После удаления тело короче авторского на 444 байта.
;   - трамплины окна обмена подписаны по байтам и получили имена ячеек
;     (tramp/trmOp/opRead/opWrite); машинный код не менялся.
;   - добавлена подпись 'DSP5' последними байтами тела: по ней загрузчик отличает
;     установленный DSP3 от псевдокурсора Cursor, занимающего ту же страницу
;     xpage (интерфейс у них общий). Адрес подписи загрузчик считает от BodyLen.
; Порты 0FFE0h..0FFE3h резидентного вызова (c12, c1B) к эхо-печати отношения не
; имеют: это клавиатурный ПП (порт A - выбор строки матрицы, порт B по 0FFE1h -
; чтение столбцов, порт C и регистр режима). Им здесь проверяется, держит ли
; оператор клавишу, поэтому они оставлены как есть.
;
; Трансляция, проверка раскладки и побайтная сверка - Dsp3SelfTest. Правки
; поведения - по одному на сборку, приёмка только живым прогоном.
;-----------------------------------------------------------------------------
; --- SUPER CP/M-80 драйвер для "Специалист_MX" ---
              ORG   0D3FDh

INI:          JMP   ini ; Вектор инициализации при загрузке драйвера.
; --- CPM <--- вектор вызова для Bios CP/M ---
CPM:          LDA   h00 ;0FFDEh
              ORA   A
              JZ    hh6 ;00-символ на экран.
              DCR   A
              JZ    hh3 ;01-опрос нажатия клавиш.
              DCR   A
              JZ    hh5 ;02-код клавиши.
Cur:          CALL  CUR
              JMP   hhh

CUR:          PUSH  D ;03-курсор для 64.
              CALL  C1E
              MOV   A,L
              ADD   A
              ADD   L
              MOV   L,H
              MVI   H,8Fh
hh0:          INR   H
              SUI   04h
              JNC   hh0
              XCHG
              LXI   H,0FCh
hh1:          DAD   H
              DAD   H
              INR   A
              JNZ   hh1
              XCHG
              MOV   A,L
              ADD   A
              ADD   A
              ADD   L
              ADD   A
              INR   A
              MOV   L,A
              MVI   B,8h
hh2:          MOV   A,D
              XRA   M
              MOV   M,A
              INR   H
              MOV   A,E
              XRA   M
              MOV   M,A
              DCR   H
              INR   L
              DCR   B
              JNZ   hh2
              LDA   Ccr
              CMA
              STA   Ccr
              POP   D
              RET

t09:          PUSH  PSW
              PUSH  H
              PUSH  D
              PUSH  B
              CALL  Ccc
              POP   B
              PUSH  B
              MOV   A,C
xxx:          CALL  vt5
              POP   B
              POP   D
              POP   H
              POP   PSW
              RET

hh3:          CALL  c12
hh4:          STA   h01 ;0FFDFh
              JMP   hhh ;0FFC6h

hh5:          CALL  c1B
              JMP   hh4

hh6:          CALL  Ccc
              LDA   h01
              CPI   7Fh
              JZ    Del
hh7:          CALL  vt5 ;<--------------------- C0F
              JMP   hhh

Ccc:          LDA   Ccr
              ORA   A
Mcr:          CNZ   CUR
              RET

;DEL (7Fh) - забой: ход влево, стирание клетки пробелом, снова влево, чтобы
;курсор остался в затёртой клетке. В 64 колонок ROM на 7Fh печатает пустую
;клетку вместо хода назад, поэтому забой собирается здесь служебными кодами
;ROM; в 80 колонок - по состоянию собственного движка (dl8).
;В нулевой позиции ничего не делается: за левый край ROM ход не выносит.
;DE сохраняется - контракт ПП 0D400h: биос CP/M возвращает из DE вершину стека
;вызывающего, поэтому вызовы ROM обёрнуты в стек (как ctlOut).
Del:          PUSH  D
              LDA   is80
              ORA   A
              JNZ   dl8
              CALL  C1E
              MOV   A,L
              ORA   A
              JZ    dlz
              MVI   C,8h
              CALL  C09
              MVI   C,20h
              CALL  C09
              MVI   C,8h
              CALL  C09
dlz:          POP   D
              JMP   hhh
;В режиме 80 печатает собственный движок драйвера, а хода влево у него нет:
;диспетчер disp80 сверяет коды только 14h, 16h, 18h, 1Fh и ESC, а 08h проваливается
;в отрисовку клетки (drawGlyph -> movePos) и берёт пиксели шрифта по неверному индексу -
;на том же стоит и ESC D, у vtLeft выставлен ровно 08h. Авторский набор
;08h,20h,08h внутри disp80 поэтому хода не даёт (прогон ZB7F 2026-12-18: буквы
;целы, на месте DEL - замусоренные клетки). Забой собирается по состоянию
;движка: младший байт col80 - колонка (старший - строка), адрес клетки по ней
;считает cellAddr; пробел печатается штатным трактом ctlOut (им пользуются ветки
;vtUp..vtLeft), а после вывода движок сам возвращает колонку вправо (SHLD col80 в
;savePos) - отсюда второе уменьшение. Нулевая колонка выходится без изменений:
;за левый край ход не выносится. Квадрат псевдокурсора снят вызовом Ccc ещё
;до разбора кода, DE сохранён PUSH D выше.
dl8:          LHLD  col80
              MOV   A,L
              ORA   A
              JZ    dlz
              DCR   L
              SHLD  col80
              MVI   C,20h
              CALL  ctlOut
              LHLD  col80
              DCR   L
              SHLD  col80
              POP   D
              JMP   hhh

ini:          XRA   A
              STA   Ccr
              LXI   H,txJ
              CALL  C18
              LDA   0C62Ch
              STA   k78
              LXI   H,0F0FAh
              SHLD  0D232h
              LXI   H,t09
              SHLD  T09+1h
              JMP   0FFD0h ; Вектор возврата в загрузчик

Ccr:          DB    0h
k78:          DB    0h

txJ:          DB    8Ah,90h,' Specialist_MX screen driver  ',0Eh,'  '
              DB    8Ah,' <F8> ',8Ah,'  * AVSh *  1996  V3.15',8Ah,0h

; --- Резидентный вызов программы ---
c12:          MVI   A,82h
              STA   0FFE3h
              XRA   A
              STA   0FFE0h
              LDA   0C62Dh
              ANI   40h
              STA   0FFE2h
              LDA   0FFE1h
              ANI   0FCh
              CPI   0FCh
              MVI   A,0h
              JZ    cc0
              DCR   A
cc0:          PUSH  PSW
No1:          LDA   0C65Fh
              CPI   31h
              JZ    IR0
              LDA   k78
              MOV   C,A
              LDA   0C62Ch
              CMP   C
              STA   k78
              CNZ   Koi
              POP   PSW
              RET

c1B:          CALL  C1B
              PUSH  PSW
              LDA   Ict
              ORA   A
              JNZ   ICT
              MVI   A,82h
              STA   0FFE3h
              MVI   A,7Fh
              STA   0FFE0h
              LDA   0C62Dh
              ANI   40h
              ORI   0Fh
              STA   0FFE2h
              LDA   0FFE1h
              ANI   4h
              JZ    Ct1
              LDA   0FFE1h
              ANI   2h
              JZ    Nor
              LDA   Zcr
              ORA   A
              JNZ   Zc0
              JMP   No1

Koi:          ORA   A
              JNZ   Ko2
              LXI   H,Ko0
              CALL  c18
              RET

Ko2:          LXI   H,Ko1
              CALL  c18
              RET

Ko0:          DB    90h,1Bh,59h,38h,3Ah,8Ah,' ',0Eh,' KOI-8 ',1Dh,' ',8Ah,0h
Ko1:          DB    90h,1Bh,59h,38h,3Ah,8Ah,' ',0Eh,' KOI-7 ',1Dh,' ',8Ah,0h

; --- Обработка кл. курсора в редакторах ---
Zcr:          DB    0h

Zc0:          POP   PSW
              PUSH  PSW
              CPI   8h
              JZ    Zc1
              CPI   18h
              JZ    Zc2
              CPI   19h
              JZ    Zc3
              CPI   1Ah
              JZ    Zc4
              JMP   No1

Zc1:          MVI   A,13h
              JMP   Zc5

Zc2:          MVI   A,4h
              JMP   Zc5

Zc3:          MVI   A,5h
              JMP   Zc5

Zc4:          MVI   A,18h
Zc5:          SHLD  Krr
              POP   H
              MOV   H,A
              PUSH  H
              LHLD  Krr
              JMP   No1


;Ячейка dDk хранит адрес, который стоял под джампом hh7 до установки
;обработчика; hh7 - сам джамп (см. переключатель 64/80). Печать строки
;из (HL) с полным обновлением экрана - c18.
dDk:          JMP   0h

c18:          CALL  Ssa
              CALL  C18
              CALL  Zvu
              CALL  Sld
              RET

; --- Обработка кодов терминала VT52 ---
vt5:          PUSH  D
              MOV   C,A
              LDA   prZ
              ORA   A
              JNZ   ESC
              MOV   A,C
              CPI   1Bh
              JZ    PRZ
wwh:          CALL  C09
              POP   D
              RET

PRZ:          MVI   A,0FFh
              STA   prZ
              MVI   A,1h
NoT:          STA   UCU
              POP   D
              RET

prZ:          DB    0h
UCU:          DB    0h
kor:          DB    0h
ddn:          DB    0h

ESC:          LDA   kor
              ORA   A
              JNZ   Kor
              MOV   A,C
              CPI   59h
              JZ    WST
              CPI   41h
              JZ    up0
              CPI   42h
              JZ    dwn
              CPI   43h
              JZ    rgh
              CPI   44h
              JZ    lft
              CPI   45h
              JZ    cls
              CPI   48h
              JZ    ugl
              CPI   4Ah
              JZ    cdw
              CPI   4Bh
              JZ    crg
              CPI   46h
              JZ    not
              CPI   4Dh
              JZ    Not
              CPI   53h
              JZ    VV0
              CPI   54h
              JZ    AA0
              LDA   UCU
              DCR   A
              STA   UCU
              JZ    KON
              POP   D
              RET

WST:          MVI   A,2h
              STA   kor
              MVI   C,1Bh
              CALL  C09
              MVI   C,59h
              JMP   wwh

Kor:          DCR   A
              STA   kor
              MOV   A,C
              JZ    KO0
              JMP   wwh

KO0:          CPI   60h
              JC    koN
              MVI   C,5Fh
koN:          CALL  C09
KON:          XRA   A
              STA   prZ
              POP   D
              RET

up0:          MVI   C,19h
              JMP   koN

dwn:          MVI   C,1Ah
              JMP   koN

rgh:          MVI   C,18h
              JMP   koN

lft:          MVI   C,8h
              JMP   koN

ugl:          MVI   C,0Ch
              JMP   koN

VV0:          MVI   C,91h
              JMP   koN

AA0:          CALL  C1E
              MOV   A,H
              ORA   A
              JZ    KON
              PUSH  H
              DCR   H
              CALL  C3C
              MVI   C,9Ah
              CALL  C09
              POP   H
              CALL  C3C
              JMP   KON

not:          MVI   A,2h
              JMP   NoT

Not:          MVI   A,1h
              JMP   NoT

cls:          MVI   C,1Fh
              JMP   koN

cdw:          CALL  C1E
              INR   H
              MOV   A,H
              MVI   H,8Fh
              MVI   B,30h
              CALL  udl
              JMP   KON

udl:          MOV   L,A
              ADD   A
              ADD   A
              ADD   L
              ADD   A
              MOV   L,A
              MOV   C,A
              LDA   0C65Ch
KXX:          INR   H
              MOV   L,C
kxX:          MOV   M,A
              INR   L
              JNZ   kxX
              DCR   B
              JNZ   KXX
              RET

crg:          CALL  C1E
              PUSH  H
              MVI   A,64d
              SUB   L
              MVI   C,20h
cr1:          CALL  C09
              DCR   A
              JNZ   cr1
              POP   H
              CALL  C3C
              JMP   KON

; --- Коррекция последовательностей Ctrl+..(^..) ---
Nor:          POP   PSW
              PUSH  PSW
              CPI   80h ;код < 80h отдать как есть (7Fh теперь пропускаем)
              JC    No1
              CPI   87h ;код >= 87h отдать как есть
              JNC   No1
              SHLD  Krr
              POP   H
              INR   H
              MOV   A,H
              ANI   7Fh
              MOV   H,A
              PUSH  H
              LHLD  Krr
              JMP   No1

Krr:          DW    0h

; --- Клавиша Ctrl для режима KOI8 ---
Ct1:          LDA   0C62Ch
              ORA   A
              JZ    Ct2
              POP   PSW
              RET

Ct2:          PUSH  B
              LDA   0C62Dh
              STA   ICt
              CALL  Zvu
Ct5:          LXI   B,27Fh
Ct4:          CALL  C1B
              INR   A
              JNZ   Ct3
              DCX   B
              MOV   A,B
              ORA   C
              JNZ   Ct4
              LDA   0C62Dh
              CMA
              STA   0C62Dh
              JMP   Ct5

ICt:          DB    0h
Ict:          DB    0h

Ct3:          DCR   A
              MOV   C,A
              LDA   ICt
              STA   0C62Dh
              MVI   A,3h
              STA   Ict
              MOV   A,C
              POP   B
              ANI   1Fh
              STA   ICt
IcT:          POP   PSW
              LDA   ICt
              RET

ICT:          DCR   A
              STA   Ict
              JMP   IcT

; --- Программа диалога с пользователем ---
IR0:          MVI   A,30h
              STA   0C65Fh
              PUSH  H
              CALL  Ssa
              LHLD  0C65Ch
              SHLD  fON
              LDA   0C62Ch
              STA   Rej
              XRA   A
              STA   0C62Ch
mMm:          LXI   H,Txi
              CALL  C18
              LDA   is80
              PUSH  PSW
              CMA
              ORA   A
              LXI   H,Ti0
              CALL  vdt
              POP   PSW
              ORA   A
              LXI   H,Ti1
              CALL  vdt
              LDA   Zcr
              ORA   A
              LXI   H,Ti2
              CALL  vdt
              LXI   H,Ti3
              CALL  C18
lp0:          CALL  C1B
              CPI   9h
              JZ    trn
              CPI   1Bh
              JZ    Ram
              CPI   1Fh
              JZ    qut
              ORA   A
              JZ    use64
              DCR   A
              JZ    use80
              DCR   A
              JZ    ZcT
              JMP   lp0

vdi:          MVI   A,8Ah
              JMP   C0F

vds:          LXI   H,Ti5
              JMP   C18

vdt:          PUSH  PSW
              CZ    vdi
              CALL  C18
              POP   PSW
              CZ    vdi
              CALL  vds
              RET

ZcT:          LDA   Zcr
              CMA
              STA   Zcr
qut:          CALL  Sld
              LHLD  fON
              SHLD  0C65Ch
              LDA   Rej
              STA   0C62Ch
              CALL  Zvu
              POP   H
              POP   PSW
              RET

fON:          DW    0h
Rej:          DB    0h

Ssa:          PUSH  H
              PUSH  D
              PUSH  B
              CALL  Ccc
              LXI   H,90F0h
              LXI   D,8E00h
              LXI   B,0A30h
Ss0:          PUSH  H
Ss1:          MOV   A,M
              STAX  D
              INX   H
              INX   D
              DCR   B
              JNZ   Ss1
              MVI   B,0Ah
              POP   H
              INR   H
              DCR   C
              JNZ   Ss0
              LDA   is80
              STA   i68
              INR   A
              LHLD  col80
              JZ    Ss2
              CALL  C1E
Ss2:          SHLD  Scu
              POP   B
              POP   D
              POP   H
              RET

Sld:          PUSH  H
              PUSH  D
              PUSH  B
              LXI   D,8E00h
              LXI   H,90F0h
              LXI   B,0A30h
Sl0:          PUSH  H
Sl1:          LDAX  D
              MOV   M,A
              INX   D
              INX   H
              DCR   B
              JNZ   Sl1
              MVI   B,0Ah
              POP   H
              INR   H
              DCR   C
              JNZ   Sl0
              LDA   is80
              MOV   C,A
              LDA   i68
              CMP   C
              JZ    Sl2
              CALL  C4E
Sl2:          LHLD  Scu
              SHLD  col80
              INR   C
              JZ    Sl3
              MOV   A,L
              CPI   40h
              JC    Sl4
              MVI   L,3Fh
Sl4:          CALL  C3C
Sl3:          LXI   H,0F0FAh
              SHLD  0D232h
              POP   B
              POP   D
              POP   H
              RET

Scu:          DW    0h
i68:          DB    0h

; --- Программа переноса блока ---
;Трамплин в окне обмена собирается четырьмя парами SHLD; пары режут
;команды пополам. Готовый вид 0FFD0h..0FFD7h:
;   STA 0FFFDh - включить страницу из A (её задаёт вызывающий);
;   MOV M,C или MOV C,M - записать/прочитать байт по HL;
;   STA 0FFFCh - вернуть основную страницу; RET.
; Команду пересылки меняют bT0/bT1, правя байт по адресу trmOp.
trn:          LXI   H,Ti4
              CALL  C18
              LXI   H,0FD32h ;32h FDh - начало STA 0FFFDh
              SHLD  tramp
              LXI   H,71FFh  ;FFh - её третий байт, 71h - MOV M,C
              SHLD  tramp+2h
              LXI   H,0FC32h ;32h FCh - начало STA 0FFFCh
              SHLD  tramp+4h
              LXI   H,0C9FFh ;FFh - её третий байт, C9h - RET
              SHLD  tramp+6h
iQq:          CALL  C1B
              CPI   1Fh
              JZ    mMm
              CPI   8h
              JZ    bT0
              CPI   18h
              JZ    bT1
              JMP   iQq

bT0:          MVI   A,opRead ;пересылка читает из чужой страницы
              STA   trmOp
              PUSH  D
              PUSH  B
              CALL  Dan
              MOV   A,C
              SUB   E
              MOV   C,A
              MOV   A,B
              SBB   D
              MOV   B,A
              INX   B
              XCHG
jj0:          XRA   A        ;A=0 - страница CP/M: по HL в ней читать
              PUSH  B
              CALL  tramp
              MOV   A,C
              POP   B
              STAX  D
              INX   H
              INX   D
              DCX   B
              MOV   A,B
              ORA   C
              JNZ   jj0
jj2:          POP   B
              POP   D
              JMP   qut

bT1:          MVI   A,opWrite ;пересылка пишет в чужую страницу
              STA   trmOp
              PUSH  D
              PUSH  B
              CALL  Dan
              MOV   A,C
              SUB   E
              MOV   C,A
              MOV   A,B
              SBB   D
              MOV   B,A
              INX   B
jj1:          PUSH  B
              LDAX  D
              MOV   C,A
              XRA   A         ;A=0 - страница CP/M: по HL в неё писать
              CALL  tramp
              POP   B
              INX   H
              INX   D
              DCX   B
              MOV   A,B
              ORA   C
              JNZ   jj1
              JMP   jj2

Dan:          XRA   A
              STA   0D225h
              LXI   H,tXO
              CALL  C18
              CALL  WWD
              SHLD  nas
              LXI   H,1810h
              CALL  C3C
              LXI   H,tX1
              CALL  C18
              CALL  WWD
              SHLD  kon
              LXI   H,181Fh
              CALL  C3C
              LXI   H,tX2
              CALL  C18
              CALL  WWD
              SHLD  kud
              LXI   H,182Dh
              CALL  C3C
              LXI   H,ttt
              CALL  C18
              CALL  Zvu
aPa:          CALL  C1B
              CPI   1Fh
              JZ    wyh
              CPI   0Dh
              JZ    WYF
              JMP   aPa

WYF:          LHLD  nas
              MOV   E,L
              MOV   D,H
              LHLD  kon
              MOV   C,L
              MOV   B,H
              LHLD  kud
              RET

Zvu:          PUSH  D
              PUSH  B
              XRA   A
              LXI   D,0E00h
              LXI   B,1400h
              CALL  C48
              POP   B
              POP   D
              RET

tim:          POP   H
wyh:          POP   H
              POP   B
              POP   D
              LHLD  fON
              SHLD  0C65Ch
              JMP   mMm

WWD:          CALL  C1E
              SHLD  KUR
eRo:          LHLD  KUR
              CALL  C3C
              LXI   H,buf
              LXI   D,400h
              CALL  C36
              JZ    tim
              MVI   M,20h
              CALL  C39
              JZ    eRo
              PUSH  H
              LHLD  KUR
              CALL  C3C
              POP   H
              MOV   A,H
              CALL  C15
              MOV   A,L
              CALL  C15
              MVI   A,20h
              CALL  C0F
              RET

KUR:          DW    0h
buf:          DB    0h,0h,0h,0h,0h
nas:          DW    0h
kon:          DW    0h
kud:          DW    0h
ttt:          DB    ' Уверен ? (ВК/СТР)',8Ah,0h
tXO:          DB    8Ah,90h,' Начало : ',0h
tX1:          DB    ' Конец : ',0h
tX2:          DB    ' Куда : ',0h
Exc:          DB    8Ah,90h,'  Выйти из CP/M ???  ',0Eh,' ',0h

; --- Выход в RAMFOS ---
Ram:          LXI   H,Exc
              CALL  C18
              LXI   H,ttt
              CALL  C18
              CALL  Zvu
cik:          CALL  C1B
              CPI   1Fh
              JZ    mMm
              CPI   0Dh
              JZ    exi
              JMP   cik

exi:          MVI   A,1h
              STA   0FFF3h
              XRA   A
              STA   0FFE8h
              MVI   A,1Fh
DLr:          DCR   A
              JNZ   DLr
DLv:          LDA   0FFE8h
              RRC
              JC    DLv
              XRA   A
              STA   0FFF3h
              STA   0FFE8h
;Переход в RAMFOS тем же способом: в окне обмена собирается
;STA 0FFFEh (порт страниц с весом 2 - страница с RAMFOS) и PCHL,
;после чего HL=0 даёт переход на нулевой адрес той страницы.
;Возврата в драйвер не предполагается, поэтому хвост трамплина
;(STA 0FFFCh и RET, оставшийся от trn) здесь не используется.
              MVI   A,80h
              LXI   H,0FE32h ;32h FEh - начало STA 0FFFEh
              SHLD  tramp
              LXI   H,0E9FFh ;FFh - её третий байт, E9h - PCHL
              SHLD  tramp+2h
              LXI   H,0h     ;нулевой адрес чужой страницы = вход RAMFOS
              JMP   tramp

Txi:          DB    8Ah,90h,' ',8Ah,0h
Ti0:          DB    ' F1 ',0Eh,' 64 ',0h
Ti1:          DB    ' F2 ',0Eh,' 80 ',0h
Ti2:          DB    ' F3 ',0Eh,' key ',0h
Ti3:          DB    8Ah,' Tab ',0Eh,' block   Esc ',0Eh,' Quit(CP/M)',8Ah,0h
Ti4:          DB    8Ah,90h,'  Перенос блока между страницами:  '
              DB    '<',1Dh,'>',8Ah,' 0 ',1Dh,' 1 ',8Ah,'     '
			  DB    '<',0Eh,'>',8Ah,' 0 ',0Eh,' 1 ',0h
Ti5:          DB    8Ah,20h,8Ah,0h

; --- Переключение 64/80 ---
;Переключение в режим 64: вывод и псевдокурсор возвращаются на ROM.
use64:        XRA   A
              STA   is80
              STA   Ccr
              LXI   H,vt5
              SHLD  hh7+1h
              SHLD  dDk+1h
              SHLD  xxx+1h
              LXI   H,CUR
              SHLD  Cur+1h
              SHLD  Mcr+1h
              JMP   qut

;Переключение в режим 80: знак и псевдокурсор берются из своего движка.
use80:        MVI   A,0FFh
              STA   is80
              CMA
              STA   Ccr
;Установка векторов движка 80: put80 в hh7, dDk и xxx, cur80 в Cur
;и Mcr; геометрия экрана - в scrPage, rowFirst и rowCount.
setVec80:     LXI   H,geoScreen
              SHLD  scrPage
              MOV   A,H
              ADD   L
              STA   endPage
              LXI   H,put80
              SHLD  hh7+1h
              SHLD  dDk+1h
              SHLD  xxx+1h
              LXI   H,geoRows
              SHLD  rowFirst
              LXI   H,0h
              SHLD  fON
              SHLD  0C65Ch
              LXI   H,cur80
              SHLD  Cur+1h
              SHLD  Mcr+1h
              JMP   qut

;Режим 80 колонок: 0 - режим 64 (вывод через ROM), иначе - свой движок.
is80:         DB    0h

; --- Начало драйвера 80 ---
; Как устроен режим 80 колонок - по разбору кода; проверено прогоном H80
; (2026-12-18). Номера служебных кодов сверены с docs/spmx/Ramfos.txt, п. 3.3.
;
; Экран 80 лежит в 9400h..BBFFh - 40 страниц по 256 байт, страница = пара
; соседних колонок. Адрес клетки: (scrPage + колонка/2)*100h + 10*номер_строки
; плюс ряд знака; формула - в cellAddr и rowOffset, там же выбор полубайта:
; четная колонка - старший полубайт, нечетная - младший (маска в C, сдвиг);
; соседний знак сохраняется именно этой маской.
; Отсюда измеренная геометрия: клетка 4 пикселя по ширине, на пиксельную
; строку знака уходит 10 байт экранной памяти.
;
; Знакогенератор - три таблицы по 8 байт на знак (7 пиксельных строк + 00h),
; индекс = код - 20h: fontKoi8 для КОИ-8, fontLat7 и fontRus7 для КОИ-7
; (старшие коды уходят в русские). Активная база - в fontPtr.
;
; Состояние движка: col80 и row80 - позиция печати (это НЕ позиция курсора
; RAMFOS), curOn80 - нарисован ли псевдокурсор, escBuf - приём ESC,
; is80 - режим 80 (0 - режим 64). Курсор RAMFOS движок не двигает: отсюда
; разъезд печати и квадрата псевдокурсора в прогонах.
;
; Вход вывода - put80 (A = код); туда переключатель режимов (use80, setVec80)
; подставляет адрес в hh7, dDk и xxx. Выход - через exit80: он восстанавливает
; DE и вершину стека вызывающего (контракт ПП 0D400h, см. Del).
; Разбор кодов в disp80: 14h, 16h, 18h - свои ветки, 20h..7Eh - печать,
; 7Fh - свой набор 08h, 20h, 08h, от 80h - ctlCodes, а прочие коды младше 20h
; (в том числе 08h влево) доходят до drawGlyph и там проходят как сдвиг
; позиции без отрисовки. Собственная ветка 18h и есть причина показания H80:
; по RAMFOS этот код значит "вправо", а движок обнуляет им колонку.
;
;Выбор знака для КОИ-7: код от 0C0h - таблица русских знаков,
;иначе латиница; адрес таблицы уходит в fontPtr.
fontSel7:     MOV   A,C
              CPI   0C0h
              JNC   rus
              LXI   H,fontLat7
fontSave:     SHLD  fontPtr
              JMP   cmdPath

rus:          LXI   H,fontRus7
              JMP   fontSave

;Точка входа вывода кода в режиме 80: A = код, DE - вершина стека
;вызывающего (держится до exit80). Сначала служебный ввод (ESC, 1Fh),
;затем выбор базы знакогенератора и разбор кода.
put80:        PUSH  D
              MOV   C,A
              CPI   1Bh
              JZ    escBegin
              LDA   escBuf
              ORA   A
              JNZ   escSeq
              MOV   A,C
              CPI   1Fh
              JZ    vtCls
;Знак берется из fontKoi8, если включен КОИ-8 (признак 0C62Ch);
;иначе выбор по коду в fontSel7.
put80Koi:     LDA   0C62Ch
              ANA   A
              JZ    fontSel7
              LXI   H,fontKoi8
              SHLD  fontPtr
;Разбор служебных кодов: ESC (1Bh) - в прием escBegin, остальные -
;в disp80. Адрес выхода (exit80) кладется на стек здесь, на него и
;возвращается исполнение узла.
cmdPath:      LXI   H,exit80
              PUSH  H
              MOV   A,C
              LXI   H,K2B
              CPI   1Bh
              MVI   A,0F0h
              JNZ   disp80
              MOV   M,A
              RET

escBuf:       DB    0h,0h,0h,0h

;Начало приема последовательности ESC: первый байт в escBuf.
escBegin:     LXI   H,escBuf
escByte:      MOV   M,A
              JMP   exit80

;Продолжение приема ESC: второй байт разбирается здесь; пара 1Bh, 59h
;уходит в позиционирование (escLocate), ходовые коды - в vtUp..vtCls,
;неизвестная последовательность пересылается в ROM-тракт как текст.
escSeq:       LXI   H,escBuf+1h
              MOV   A,M
              ORA   A
              JNZ   escPair
              MOV   A,C
              CPI   59h     ;curs
              JZ    escByte
              CPI   41h     ;up
              JZ    vtUp
              CPI   42h
              JZ    vtDown  ;dwn
              CPI   43h
              JZ    vtRight ;rgh
              CPI   44h
              JZ    vtLeft  ;lft
              CPI   45h
              JZ    vtCls   ;cls
              CPI   48h
              JZ    vtHome  ;ugl
              CPI   4Ah
              JZ    Bh8     ;cdw
              CPI   4Bh
              JZ    Bh9     ;crg
              CPI   46h
              JZ    escByte ;not
              CPI   4Dh
              JZ    escByte ;Not
              CPI   53h
              JZ    vtScrollDown
              CPI   54h
              JZ    vtScrollUp
              PUSH  B
              MVI   C,1Bh
              CALL  ctlOut
              POP   B
              JMP   vtSend

;ESC S: сдвиг экрана вниз от курсора (код 91h через ROM).
vtScrollDown: LHLD  col80
              MVI   L,0h
              CALL  C3C
              MVI   C,91h
              CALL  C09
              MOV   H,L
              CALL  C3C
              JMP   escDone

;ESC T: сдвиг экрана вверх от нижней служебной строки (код 9Ah).
vtScrollUp:   LHLD  col80
              MOV   A,H
              ORA   A
              JZ    escDone
              DCR   H
              MVI   L,0h
              CALL  C3C
              MVI   C,9Ah
              CALL  C09
              MOV   H,L
              CALL  C3C
              JMP   escDone

vtUp:         MVI   C,19h
;Отдать служебный код ROM-путем (ctlOut) и обновить позицию.
vtSend:       CALL  ctlOut
              JMP   escDone

vtDown:       MVI   C,1Ah
              JMP   vtSend

;ESC C: отдает 18h, а в этом движке это "в начало строки" - см. colHome.
vtRight:      MVI   C,18h
              JMP   vtSend

;ESC D: отдает 08h (ход влево по RAMFOS); код младше 20h, поэтому
;проходит как сдвиг позиции без отрисовки - прогоном H80 подтверждено,
;что ход есть.
vtLeft:       MVI   C,8h
              JMP   vtSend

;ESC E: очистка экрана кодом 1Fh, позиция - в начало.
vtCls:        MVI   C,1Fh
              CALL  C09
;ESC H: позиция в начало экрана.
vtHome:       LXI   H,0h
              JMP   setPos

Bh8:          LHLD  col80
              INR   H
              LXI   D,geoScreen
              DCR   E
              MOV   A,H
              MOV   H,E
              MOV   B,D
              CALL  udl
              JMP   escDone

Bh9:          LHLD  col80
              MOV   A,H
              ADD   A
              ADD   A
              ADD   H
              ADD   A
              MOV   H,A
              XRA   A
              MOV   A,L
              RAR
              MVI   C,0F0h
              JC    Cj0
              MVI   C,0h
Cj0:          MOV   L,A
              LDA   setVec80+1h
              ADD   L
              MOV   L,H
              MOV   H,A
              MVI   B,0Ah
Cj1:          MOV   A,M
              ANA   C
              MOV   M,A
              INR   L
              DCR   B
              JNZ   Cj1
              INR   H
              LDA   endPage
              CMP   H
              JZ    escDone
              XCHG
              LXI   H,0h
              DAD   SP
              XCHG
              LDA   0C65Ch
              MOV   B,A
              MOV   C,A
              LDA   endPage
Cj3:          SPHL
              PUSH  B
              PUSH  B
              PUSH  B
              PUSH  B
              PUSH  B
              INR   H
              CMP   H
              JNZ   Cj3
              XCHG
              SPHL
              JMP   escDone

;Старшая часть адреса конца экрана 80: к scrPage прибавлен младший байт
;geoScreen, то есть BCh. По нему циклы стирания находят последнюю страницу.
endPage:      DB    0h

;Служебный вывод кода из C тем же трактом put80, но с сохранением DE;
;пользуются ветки VT52 (vtSend) и забой (dl8).
ctlOut:       PUSH  D
              JMP   put80Koi

;Продолжение собранной последовательности ESC: досылает в escBuf байты
;координат; код 4Dh выходит без изменений.
escPair:      CPI   4Dh
              JZ    escDone
              INX   H
              MOV   A,M
              ORA   A
              JNZ   escLocate
              MOV   M,C
              JMP   exit80

;Позиционирование 1Bh, 59h, (20h + строка), (20h + позиция): оба
;байта уходят в col80 и row80. Прогоном H80 подтверждено: печать
;ложится ровно в запрошенную клетку.
escLocate:    DCX   H
              MOV   A,M
              CPI   46h
              JZ    escDone
              INX   H
              MOV   B,M
              MOV   A,B
              SUI   20h
              MOV   H,A
              MOV   A,C
              SUI   20h
              MOV   L,A
;Поставить позицию из HL в col80 и row80 и выйти, очистив прием ESC.
setPos:       SHLD  col80
;Очистить прием ESC и выйти из узла.
escDone:      CALL  escClear
              JMP   exit80

;Сброс буфера приема ESC (escBuf).
escClear:     LXI   H,0h
              SHLD  escBuf
              SHLD  escBuf+2h
              RET

;Диспетчер движка 80. Коды 14h, 16h и 18h разбираются здесь;
;20h..7Eh - печать, 7Fh - набор 08h, 20h, 08h (хода влево он не дает,
;см. dl8), от 80h - ctlCodes, коды младше 20h доходят до drawGlyph и
;там только сдвигают позицию (movePos).
disp80:       MOV   A,M
              ORA   A
              JNZ   K24
              MOV   A,C
              CPI   14h
              JZ    K12
              CPI   16h
              JZ    K16
              CPI   18h
              JZ    colHome
              CPI   7Fh
              JC    drawGlyph
              SUI   7Fh
              JNZ   ctlCodes
              MVI   A,8h
              CALL  put80
              MVI   A,20h
              CALL  put80
              MVI   A,8h
              CALL  put80
              RET

;Коды от 80h: 82h и 83h включают и выключают псевдокурсор (curOn80);
;младшие ветки пишут признак в K2C - назначение признака по коду
;не разобрано.
ctlCodes:     SUI   3h
              RC
              SUI   2h
              JNC   K06
              LXI   H,curOn80
              INR   A
              MOV   M,A
              RET

K06:          SUI   02h
              JNC   K08
K07:          LXI   H,K2C
              INR   A
              CMA
              MOV   M,A
              RET

K08:          RZ
              SUI   2h
              JC    K07
              SUI   18h
              RC
              ADI   20h
;Отрисовка знака: глиф = fontPtr + 8*(код - 20h), клетка - cellAddr,
;далее цикл drawRows. Коды младше 20h уходят в movePos - ход без
;отрисовки.
drawGlyph:    MVI   H,20h
              SUB   H
              JC    movePos
              MOV   L,A
              DAD   H
              DAD   H
              DAD   H
              XCHG
              LHLD  fontPtr
              DAD   D
              XCHG
              CALL  cellAddr
              XCHG
              MVI   A,9h
drawRows:     PUSH  PSW
              PUSH  H
              MOV   A,M
              MOV   H,B
              DCR   H
              JZ    drawLowNib
              RLC
              RLC
              RLC
              RLC
drawLowNib:   MOV   H,A
              XCHG
              MOV   A,C
              ANA   M
              ORA   D
              MOV   M,A
              INR   L
              XCHG
              POP   H
              INX   H
              POP   PSW
              DCR   A
              JNZ   drawRows
              MVI   A,0F5h
;Переход к следующей позиции после вывода знака; здесь же служебные
;ходы (коды младше 20h). Точный расчет границ поля и переноса по
;коду не разобран.
movePos:      LHLD  col80
              CALL  K1D
              XCHG
              MOV   C,E
              MOV   A,E
              MVI   E,0h
              ORA   A
              JM    K0D
              RAR
              LXI   H,K34
              INR   D
              CMP   M
              JNC   K0D
              MOV   E,C
              DCR   D
K0D:          MOV   A,D
              INR   D
              ORA   A
              JM    savePos
              DCR   D
              LXI   H,rowCount
              CMP   M
              JC    savePos
              PUSH  D
              LXI   H,0h
              DAD   SP
              SHLD  savedSp
              LDA   rowFirst
              CALL  scrLine
K0E:          MOV   A,C
              ADI   0Ah
              MOV   L,A
              SPHL
              MOV   L,C
              MVI   A,0F0h
K0F:          POP   D
              MOV   M,E
              INR   L
              MOV   M,D
              INR   L
              POP   D
              MOV   M,E
              INR   L
              MOV   M,D
              INR   L
              CMP   L
              JNC   K0F
              XRA   A
K10:          MOV   M,A
              INR   L
              JNZ   K10
              INR   H
              DCR   B
              JNZ   K0E
              LHLD  savedSp
              SPHL
              POP   D
              LDA   rowCount
              DCR   A
              MOV   D,A
;Записать позицию печати из DE в col80 и row80; возврат - через exit80.
savePos:      XCHG
              SHLD  col80
              RET

K12:          LHLD  col80
              PUSH  H
              CALL  K16
              POP   H
              PUSH  H
              LDA   rowCount
              SUB   H
K13:          DCR   A
              JZ    K14
              PUSH  PSW
              LXI   H,row80
              INR   M
              CALL  colHome
              POP   PSW
              JMP   K13

K14:          POP   H
              SHLD  col80
              RET

;Код 18h: обнуляет колонку. По RAMFOS (п. 3.3) этот код значит
;"вправо", поэтому ESC C (vtRight) вместо хода вправо ставит печать
;в нулевую колонку - так и показал прогон H80.
colHome:      XRA   A
              STA   col80
K16:          LHLD  col80
              MOV   A,L
              PUSH  H
              RAR
              MVI   C,20h
              CC    put80
              CALL  cellAddr
              XTHL
              LDA   row80
              CMP   H
              POP   D
              SHLD  col80
              RNZ
              LHLD  scrPage
              MOV   A,D
              SUB   L
              MOV   B,A
              MOV   A,H
              SUB   B
              MOV   B,A
              XRA   A
K17:          PUSH  D
              MVI   C,9h
K18:          STAX  D
              INR   E
              DCR   C
              JNZ   K18
              POP   D
              INR   D
              DCR   B
              JNZ   K17
              RET

;Выход из узла 80: возвращает DE и вершину стека вызывающего;
;адрес на стек кладет cmdPath.
exit80:       POP   D
              RET

;Псевдокурсор режима 80: XOR по девяти байтам клетки, состояние -
;в curOn80.
cur80:        LDA   curOn80 ; -- курсор для 80.
              ORA   A
              RZ
              CALL  cellAddr
              MVI   B,9h
              MOV   A,C
              CMA
              MOV   C,A
K1B:          MOV   A,C
              XRA   M
              MOV   M,A
              INR   L
              DCR   B
              JNZ   K1B
              LDA   Ccr
              CMA
              STA   Ccr
              RET

;Адрес пиксельной строки экрана 80 (9400h + 10*строка), число
;страниц - в B; пользуются перекладкой экрана при прокрутке.
scrLine:      CALL  rowOffset
              MOV   C,A
              LHLD  scrPage
              MOV   B,H
              MOV   H,L
              RET

K1D:          DCR   H
              ADI   6h
              RZ
              INR   H
              INR   L
              ADI   5h
              RZ
              DCR   L
              ADI   8h
              JZ    K20
              INR   A
              MVI   C,1Fh
K1E:          CZ    C09
              JZ    K1F
              INR   H
              ADI   2h
              RZ
              DCR   H
              DCR   L
              ADI   2h
              RZ
              INR   L
              INR   A
              CZ    K3A
              ADI   6h
              RNZ
K1F:          MOV   H,A
K20:          MOV   L,A
              RET

K3A:          PUSH  B
              MVI   C,7h
              CALL  C09
              POP   B
              RET

;Адрес клетки текущей позиции: старшая часть - страница пары колонок
;(scrPage + col80/2), младшая - rowBase; младший бит колонки задает
;маску и сдвиг полубайта (на выходе B и C).
cellAddr:     LDA   scrPage
              MOV   H,A
              LDA   col80
              ORA   A
              RAR
              PUSH  PSW
              ADD   H
              MOV   H,A
              POP   PSW
              MVI   C,0F0h
              MVI   B,1h
              JC    rowBase
              MVI   C,0Fh
              DCR   B
;Номер строки с учетом первой (rowFirst).
rowBase:      LDA   rowFirst
              MOV   L,A
              LDA   row80
              ADD   L
;Смещение строки знака внутри страницы: 10 байт на строку.
rowOffset:    MOV   L,A
              ADD   A
              ADD   A
              ADD   L
              ADD   A
              MOV   L,A
              RET

K24:          ANI   3h
              JZ    K25
              MVI   M,0h
              MOV   A,C
              ANI   0F0h
              RRC
              RRC
              RRC
              RRC
              SUI   4h
              RC
              SUI   2h
              RNC
              JMP   K07

K25:          MOV   A,C
              CPI   5Eh
              JNZ   K26
              INR   M
              RET

K26:          ORA   A
              MOV   A,M
              MVI   M,0h
              RP
              LXI   D,col80
              SUI   0F8h
              JZ    K27
              LXI   D,row80
              MVI   A,0F8h
K27:          MOV   M,A
              MOV   A,C
              ANI   7Fh
              STAX  D
              RET

K2B:          DB    00h
K2C:          DB    00h
savedSp:      DB    00h,00h
col80:        DB    00h ;-курсор 80: Позиция.
row80:        DB    00h ;-           Строка.
;Признак псевдокурсора режима 80: 0 - не нарисован, 0FFh - нарисован.
curOn80:      DB    0FFh ; 0-без курсора, 0FFh-с курсором.

;Знакогенератор КОИ-8: 8 байт на знак, индекс = код - 20h.
fontKoi8:     DB    00h,00h,00h,00h,00h,00h,00h,00h
              DB    00h,02h,02h,02h,02h,02h,00h,02h
			  DB    00h,05h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,05h,07h,05h,07h,05h,00h
              DB    00h,02h,07h,04h,07h,01h,07h,02h
			  DB    00h,04h,04h,01h,02h,04h,01h,01h
			  DB    00h,02h,05h,02h,05h,05h,05h,03h
			  DB    00h,02h,02h,04h,00h,00h,00h,00h
              DB    00h,02h,04h,04h,04h,04h,04h,02h
			  DB    00h,02h,01h,01h,01h,01h,01h,02h
			  DB    00h,00h,00h,05h,02h,05h,00h,00h
              DB    00h,00h,02h,02h,07h,02h,02h,00h
              DB    00h,00h,00h,00h,00h,02h,02h,04h
			  DB    00h,00h,00h,00h,07h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,02h,02h
			  DB    00h,00h,01h,01h,02h,02h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,02h,06h,02h,02h,02h,02h,02h
			  DB    00h,02h,05h,01h,01h,02h,04h,07h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,01h,02h,04h,05h,07h,01h,01h
			  DB    00h,07h,04h,06h,01h,01h,05h,02h
			  DB    00h,02h,05h,04h,06h,05h,05h,02h
			  DB    00h,07h,01h,01h,02h,02h,02h,02h
			  DB    00h,02h,05h,05h,02h,05h,05h,02h
			  DB    00h,02h,05h,05h,03h,01h,05h,02h
			  DB    00h,00h,00h,02h,00h,00h,02h,00h
              DB    00h,00h,00h,02h,00h,00h,02h,04h
			  DB    00h,00h,01h,02h,04h,02h,01h,00h
              DB    00h,00h,00h,07h,00h,07h,00h,00h
              DB    00h,00h,04h,02h,01h,02h,04h,00h
              DB    00h,02h,05h,01h,02h,02h,00h,02h
			  DB    00h,02h,07h,07h,07h,07h,04h,03h
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,06h,05h,05h,05h,05h,05h,06h
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,07h,04h,04h,06h,04h,04h,04h
			  DB    00h,02h,04h,04h,05h,05h,05h,02h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,07h,02h,02h,02h,02h,02h,07h
			  DB    00h,01h,01h,01h,01h,05h,05h,02h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,04h,04h,04h,04h,04h,04h,07h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,03h
			  DB    00h,06h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,04h,02h,01h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,05h,05h,05h,02h
			  DB    00h,05h,05h,07h,07h,07h,07h,02h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,02h,02h,02h
			  DB    00h,07h,01h,01h,02h,04h,04h,07h
			  DB    00h,06h,04h,04h,04h,04h,04h,06h
			  DB    00h,00h,04h,04h,02h,02h,01h,01h
			  DB    00h,03h,01h,01h,01h,01h,01h,03h
			  DB    00h,02h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,00h,07h
			  DB    00h,0Ah,0Dh,0Dh,0Dh,0Dh,0Dh,0Ah
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,07h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,05h,05h,05h,05h,07h
			  DB    00h,02h,05h,05h,05h,05h,05h,0Fh
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,02h,07h,07h,07h,07h,02h,02h
			  DB    00h,07h,05h,04h,04h,04h,04h,04h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,07h,00h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,05h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,07h,05h,05h,05h,05h,05h,05h
			  DB    00h,03h,05h,05h,03h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,03h,01h,05h,02h
			  DB    00h,05h,07h,07h,02h,07h,07h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,04h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,04h,06h,05h,05h,06h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,05h,05h,05h,07h,07h,07h,07h
			  DB    00h,02h,05h,01h,03h,01h,05h,02h
			  DB    00h,0Ah,0Ah,0Ah,0Eh,0Eh,0Eh,0Fh
			  DB    00h,05h,05h,05h,05h,03h,01h,01h
			  DB    00h,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh
			  DB    87h,4Fh

;Знакогенератор КОИ-7, латиница: 8 байт на знак, индекс = код - 20h.
fontLat7:     DB    00h,00h,00h,00h,00h,00h,00h,00h
              DB    00h,02h,02h,02h,02h,02h,00h,02h
			  DB    00h,05h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,05h,07h,05h,07h,05h,00h
              DB    00h,02h,07h,04h,07h,01h,07h,02h
			  DB    00h,04h,04h,01h,02h,04h,01h,01h
			  DB    00h,02h,05h,02h,05h,05h,05h,03h
			  DB    00h,02h,02h,04h,00h,00h,00h,00h
              DB    00h,02h,04h,04h,04h,04h,04h,02h
			  DB    00h,02h,01h,01h,01h,01h,01h,02h
			  DB    00h,00h,00h,05h,02h,05h,00h,00h
              DB    00h,00h,02h,02h,07h,02h,02h,00h
              DB    00h,00h,00h,00h,00h,02h,02h,04h
			  DB    00h,00h,00h,00h,07h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,02h,02h
			  DB    00h,00h,01h,01h,02h,02h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,02h,06h,02h,02h,02h,02h,02h
			  DB    00h,02h,05h,01h,01h,02h,04h,07h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,01h,02h,04h,05h,07h,01h,01h
			  DB    00h,07h,04h,06h,01h,01h,05h,02h
			  DB    00h,02h,05h,04h,06h,05h,05h,02h
			  DB    00h,07h,01h,01h,02h,02h,02h,02h
			  DB    00h,02h,05h,05h,02h,05h,05h,02h
			  DB    00h,02h,05h,05h,03h,01h,05h,02h
			  DB    00h,00h,00h,02h,00h,00h,02h,00h
              DB    00h,00h,00h,02h,00h,00h,02h,04h
			  DB    00h,00h,01h,02h,04h,02h,01h,00h
              DB    00h,00h,00h,07h,00h,07h,00h,00h
              DB    00h,00h,04h,02h,01h,02h,04h,00h
              DB    00h,02h,05h,01h,02h,02h,00h,02h
			  DB    00h,02h,07h,07h,07h,07h,04h,03h
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,06h,05h,05h,05h,05h,05h,06h
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,07h,04h,04h,06h,04h,04h,04h
			  DB    00h,02h,04h,04h,05h,05h,05h,02h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,07h,02h,02h,02h,02h,02h,07h
			  DB    00h,01h,01h,01h,01h,05h,05h,02h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,04h,04h,04h,04h,04h,04h,07h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,03h
			  DB    00h,06h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,04h,02h,01h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,05h,05h,05h,02h
			  DB    00h,05h,05h,07h,07h,07h,07h,02h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,02h,02h,02h
			  DB    00h,07h,01h,01h,02h,04h,04h,07h
			  DB    00h,06h,04h,04h,04h,04h,04h,06h
			  DB    00h,00h,04h,04h,02h,02h,01h,01h
			  DB    00h,03h,01h,01h,01h,01h,01h,03h
			  DB    00h,02h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,00h,07h
			  DB    00h,00h,03h,04h,06h,04h,04h,07h
			  DB    00h,00h,02h,05h,05h,05h,05h,03h
			  DB    00h,04h,04h,06h,05h,05h,05h,06h
			  DB    00h,00h,02h,05h,04h,04h,05h,02h
			  DB    00h,01h,01h,03h,05h,05h,05h,03h
			  DB    00h,00h,02h,05h,05h,06h,04h,03h
			  DB    00h,02h,05h,04h,06h,04h,04h,04h
			  DB    00h,00h,02h,05h,05h,03h,01h,06h
			  DB    00h,04h,04h,06h,05h,05h,05h,05h
			  DB    00h,02h,00h,02h,02h,02h,02h,02h
			  DB    00h,01h,00h,01h,01h,01h,05h,02h
			  DB    00h,04h,04h,05h,06h,05h,05h,05h
			  DB    00h,04h,04h,04h,04h,04h,04h,02h
			  DB    00h,00h,05h,07h,05h,05h,05h,05h
			  DB    00h,00h,06h,05h,05h,05h,05h,05h
			  DB    00h,00h,02h,05h,05h,05h,05h,02h
			  DB    00h,00h,06h,05h,05h,06h,04h,04h
			  DB    00h,00h,03h,05h,05h,03h,01h,01h
			  DB    00h,00h,03h,04h,04h,04h,04h,04h
			  DB    00h,00h,02h,05h,04h,01h,05h,02h
			  DB    00h,04h,04h,06h,04h,04h,04h,03h
			  DB    00h,00h,05h,05h,05h,05h,05h,03h
			  DB    00h,00h,05h,05h,05h,05h,05h,02h
			  DB    00h,00h,05h,05h,07h,07h,07h,02h
			  DB    00h,00h,05h,05h,02h,02h,05h,05h
			  DB    00h,00h,05h,05h,05h,07h,01h,06h
			  DB    00h,00h,07h,01h,01h,04h,04h,07h
			  DB    00h,01h,02h,02h,06h,02h,02h,01h
			  DB    00h,02h,02h,02h,02h,02h,02h,02h
			  DB    00h,04h,02h,02h,03h,02h,02h,04h
			  DB    00h,07h,00h,00h,00h,00h,00h,00h
              DB    00h,07h,07h,07h,07h,07h,07h,07h
			  DB    87h,4Fh

;Знакогенератор КОИ-7, русские знаки (коды от 0C0h).
fontRus7:     DB    00h,00h,00h,00h,00h,00h,00h,00h
              DB    00h,02h,02h,02h,02h,02h,00h,02h
			  DB    00h,05h,05h,00h,00h,00h,00h,00h
              DB    00h,00h,05h,07h,05h,07h,05h,00h
              DB    00h,02h,07h,04h,07h,01h,07h,02h
			  DB    00h,04h,04h,01h,02h,04h,01h,01h
			  DB    00h,02h,05h,02h,05h,05h,05h,03h
			  DB    00h,02h,02h,04h,00h,00h,00h,00h
              DB    00h,02h,04h,04h,04h,04h,04h,02h
			  DB    00h,02h,01h,01h,01h,01h,01h,02h
			  DB    00h,00h,00h,05h,02h,05h,00h,00h
              DB    00h,00h,02h,02h,07h,02h,02h,00h
              DB    00h,00h,00h,00h,00h,02h,02h,04h
			  DB    00h,00h,00h,00h,07h,00h,00h,00h
              DB    00h,00h,00h,00h,00h,00h,02h,02h
			  DB    00h,00h,01h,01h,02h,02h,04h,04h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,02h,06h,02h,02h,02h,02h,02h
			  DB    00h,02h,05h,01h,01h,02h,04h,07h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,01h,02h,04h,05h,07h,01h,01h
			  DB    00h,07h,04h,06h,01h,01h,05h,02h
			  DB    00h,02h,05h,04h,06h,05h,05h,02h
			  DB    00h,07h,01h,01h,02h,02h,02h,02h
			  DB    00h,02h,05h,05h,02h,05h,05h,02h
			  DB    00h,02h,05h,05h,03h,01h,05h,02h
			  DB    00h,00h,00h,02h,00h,00h,02h,00h
              DB    00h,00h,00h,02h,00h,00h,02h,04h
			  DB    00h,00h,01h,02h,04h,02h,01h,00h
              DB    00h,00h,00h,07h,00h,07h,00h,00h
              DB    00h,00h,04h,02h,01h,02h,04h,00h
              DB    00h,02h,05h,01h,02h,02h,00h,02h
			  DB    00h,00h,0Ah,0Dh,0Dh,0Dh,0Dh,0Ah
			  DB    00h,00h,02h,05h,05h,05h,05h,03h
			  DB    00h,03h,04h,02h,05h,05h,05h,02h
			  DB    00h,00h,05h,05h,05h,05h,05h,07h
			  DB    00h,00h,02h,05h,05h,05h,05h,0Fh
			  DB    00h,00h,02h,05h,05h,06h,04h,03h
			  DB    00h,00h,02h,07h,07h,07h,02h,02h
			  DB    00h,00h,07h,04h,04h,04h,04h,04h
			  DB    00h,00h,05h,05h,02h,02h,05h,05h
			  DB    00h,00h,05h,05h,05h,05h,05h,03h
			  DB    00h,00h,07h,00h,05h,05h,05h,03h
			  DB    00h,00h,05h,05h,06h,05h,05h,05h
			  DB    00h,00h,02h,05h,05h,05h,05h,05h
			  DB    00h,00h,05h,07h,05h,05h,05h,05h
			  DB    00h,00h,05h,05h,05h,07h,05h,05h
			  DB    00h,00h,02h,05h,05h,05h,05h,02h
			  DB    00h,00h,07h,05h,05h,05h,05h,05h
			  DB    00h,00h,03h,05h,05h,03h,05h,05h
			  DB    00h,00h,06h,05h,05h,06h,04h,04h
			  DB    00h,00h,02h,05h,04h,04h,05h,02h
			  DB    00h,00h,07h,02h,02h,02h,02h,02h
			  DB    00h,00h,05h,05h,05h,03h,01h,06h
			  DB    00h,00h,05h,07h,02h,07h,07h,05h
			  DB    00h,00h,06h,05h,06h,05h,05h,06h
			  DB    00h,00h,04h,04h,06h,05h,05h,06h
			  DB    00h,00h,05h,04h,06h,05h,05h,06h
			  DB    00h,00h,06h,01h,02h,01h,05h,02h
			  DB    00h,00h,05h,05h,07h,07h,07h,07h
			  DB    00h,00h,06h,01h,03h,01h,05h,02h
			  DB    00h,00h,0Ah,0Ah,0Eh,0Eh,0Eh,0Fh
			  DB    00h,00h,05h,05h,05h,03h,01h,01h
			  DB    00h,00h,0Ch,04h,06h,05h,05h,06h
			  DB    00h,0Ah,0Dh,0Dh,0Dh,0Dh,0Dh,0Ah
			  DB    00h,02h,05h,05h,05h,07h,05h,05h
			  DB    00h,07h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,05h,05h,05h,05h,07h
			  DB    00h,02h,05h,05h,05h,05h,05h,0Fh
			  DB    00h,07h,04h,04h,06h,04h,04h,07h
			  DB    00h,02h,07h,07h,07h,07h,02h,02h
			  DB    00h,07h,05h,04h,04h,04h,04h,04h
			  DB    00h,05h,05h,05h,02h,05h,05h,05h
			  DB    00h,05h,05h,05h,05h,05h,05h,03h
			  DB    00h,07h,00h,05h,05h,05h,05h,03h
			  DB    00h,05h,05h,05h,06h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,05h
			  DB    00h,05h,07h,05h,05h,05h,05h,05h
			  DB    00h,05h,05h,05h,07h,05h,05h,05h
			  DB    00h,02h,05h,05h,05h,05h,05h,02h
			  DB    00h,07h,05h,05h,05h,05h,05h,05h
			  DB    00h,03h,05h,05h,03h,05h,05h,05h
			  DB    00h,06h,05h,05h,05h,06h,04h,04h
			  DB    00h,02h,05h,04h,04h,04h,05h,02h
			  DB    00h,07h,02h,02h,02h,02h,02h,02h
			  DB    00h,05h,05h,05h,03h,01h,05h,02h
			  DB    00h,05h,07h,07h,02h,07h,07h,05h
			  DB    00h,06h,05h,05h,06h,05h,05h,06h
			  DB    00h,04h,04h,06h,05h,05h,05h,06h
			  DB    00h,05h,05h,04h,06h,05h,05h,06h
			  DB    00h,02h,05h,01h,02h,01h,05h,02h
			  DB    00h,05h,05h,05h,07h,07h,07h,07h
			  DB    00h,02h,05h,01h,03h,01h,05h,02h
			  DB    00h,0Ah,0Ah,0Ah,0Eh,0Eh,0Eh,0Fh
			  DB    00h,05h,05h,05h,05h,03h,01h,01h
			  DB    00h,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh,0Fh
			  DB    87h,4Fh

scrPage:      DB    0h
K34:          DB    0h
fontPtr:      DB    0h,0h,0h
rowFirst:     DB    0h
rowCount:     DB    0h

;Геометрия текста режима 80: старший байт - число строк, младший -
;номер первой строки.
geoRows:      EQU   1900h ;Ст.байт=кол-во строк, мл.байт=номер 1-й строки.
;Геометрия экрана 80: старший байт - длина строки (28h байт, по байту на
;пару соседних колонок), младший - первая страница экрана (9400h).
geoScreen:    EQU   2894h ;Ст.байт=длина строки(байт), мл.байт=старшему
;              экранному байту размещения экрана 80.

;Используемая в режиме 80 матрица 7х3, интервал между символа-
;ми 1 точка.

hhh:          EQU   0FFC6h ;-Вектор возврата в Bios CP/M.
h00:          EQU   0FFDEh ;-признак операции.
h01:          EQU   0FFDFh ;-входные/выходные данные.

;Трамплин доступа к чужой странице драйвер собирает в окне обмена
;пароми через SHLD (trn, exi): границы пар не совпадают с границами
;команд, поэтому код команды виден только по байтам. Ниже - имена
;для тех мест трамплина, которые правятся по отдельности.

tramp:        EQU   0FFD0h   ;-адрес трамплина в окне обмена страницами.
trmOp:        EQU   tramp+3h ;-байт команды трамплина: то чтение, то запись.
opRead:       EQU   4Eh      ;-MOV C,M, прочитать байт чужой страницы.
opWrite:      EQU   71h      ;-MOV M,C, записать байт в чужую страницу.

;Явный признак установленного драйвера: считывает его загрузчик перед установкой,
;чтобы не принять за DSP3 псевдокурсор Cursor из ступени boot2.1 - интерфейс и
;таблица операций у них одинаковые, по странице драйверы не различить. Признак
;держится последними байтами тела: адрес загрузчик считает от длины
;(0D3FDh + BodyLen - SigLen), метки между модулями не общие. Длину и признак
;сверяет Dsp3SelfTest: разойдутся - загрузчик перестанет узнавать свой драйвер.
sigDsp:       DB    'DSP315'

; --- конец исходника ассемблера RAMFOS ---