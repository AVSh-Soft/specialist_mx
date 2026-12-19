;-----------------------------------------------------------------------------
; DSP3 v3.15 - загрузчик драйвера: первая часть сборки DSP315.COM, ORG 0100h.
; Оригинал - v3.14 (AVSh, 1996), наша сборка отличается (см. DSP3.ASM).
;
; Работает из-под CP/M, а CP/M занимает дополнительную страницу ОЗУ: верх
; основной страницы (0D3FDh и выше) загрузчику напрямую не виден. Доступ к чужой
; странице собирается трамплином в окне обмена страницами, с 0FFD0h, и вызывается
; как CALL 0FFD0h:
;   trRead - прочитать байт основной страницы: запись в 0FFFCh включает основную,
;            MOV C,M берёт байт по HL, запись в 0FFFDh возвращает дополнительную
;            (её номер задаёт значение в A);
;   trWrite- тот же трамплин, только читает не MOV C,M, а пишет MOV M,C: им тело
;            и переносится в основную страницу. Второй шаблон, а не правка байта
;            команды у trRead: за чтение отвечал четвёртый байт окна, о чём
;            говорил только адрес 0FFD0h+3h, и любой сдвиг кода молча ломал
;            перенос.
;   trBack - возврат в CP/M по 0FFD0h; trBody - вход в тело драйвера по 0FFD7h.
; Окно обмена принадлежит не нам (с 0FFD0h - свой трамплин RAMFOS), поэтому его
; первые 16 байтов сохраняются в buf и возвращаются на место перед каждым выходом
; в CP/M - restwin.
; Длинны переносимых блоков берутся из меток, а не печатаются числами: блок
; меняется вместе с телом, а число в MVI осталось бы прежним молча.
; BodyLen обязана равняться фактическому размеру тела (DSP3.ASM): переносится
; ровно BodyLen байтов, лишнее молча остаётся в файле, недостающее обрывает
; драйвер.
;
; Трансляция, проверка раскладки и побайтная сверка - Dsp3SelfTest.
;-----------------------------------------------------------------------------

	ORG  0100h

	LXI  H,0FFD0h     ;сохранить чужие байты окна обмена
	LXI  D,buf
	MVI  B,bufLen
	CALL cpblock
	LXI  H,trRead     ;в окно обмена становится трамплин чтения
	LXI  D,0FFD0h
	MVI  B,trReadLen
	CALL cpblock
;Драйвер занимает страницу xpage (0D400h), поэтому сначала проверка, чем она занята.
;Первая - по старшему байту адреса из ячейки RAMFOS 0C814h: не ниже 0D4h - значит в
;xpage что-то уже стоит (старая версия DSP). Почему выбран именно 0C814h, по имеющимся
;документам не проверялось. Далее - на уже установленный DSP3: интерфейс у него общий
;с псевдокурсором Cursor из ступени boot2.1 (тот же LDA 0FFDEh и та же таблица
;операций), поэтому одним байтом страницы драйверы не различить и прежний признак -
;байт 0D40Fh (CDh, CALL в таблице операций) - подходил обоим: под загрузчиком со
;ступенью boot2.1 проверка срабатывала всегда и не давала встать поверх курсора.
;Различают теперь два признака: явный - подпись 'DSP5' последними байтами тела, и
;косвенный, для сборок без подписи (авторская 3.14) - вектор инициализации по 0D3FDh,
;JMP внутрь страницы; Cursor этими тремя байтами не владеет. Чтения идут через
;трамплин - собственная страница CP/M сверху закрыта.
	LXI  H,0C814h
	XRA  A
	CALL 0FFD0h
	MOV  A,C
	CPI  0D4h
	JNC  oldAct
	LXI  H,0D400h     ;признак нашего интерфейса: LDA 0FFDEh - есть и у Cursor, и у DSP3
	XRA  A
	CALL 0FFD0h
	MOV  A,C
	CPI  03Ah
	JNZ  freepg
	LXI  H,0D401h
	XRA  A
	CALL 0FFD0h       ;второй байт команды: DEh
	MOV  A,C
	CPI  0DEh
	JNZ  freepg
	LXI  H,SigOrg     ;явный признак: подпись в конце тела установленного драйвера
	MVI  B,SigLen
	LXI  D,sigRef
siglp:	XRA  A
	CALL 0FFD0h       ;C - байт страницы драйвера
	LDAX D            ;A - ожидаемый байт, он в нашей странице, читать можно прямо
	CMP  C
	JNZ  novect
	INX  D
	INX  H
	DCR  B
	JNZ  siglp
	JMP  dspAct
novect:	LXI  H,0D3FDh     ;подписи нет: смотреть вектор инициализации другой сборки
	XRA  A
	CALL 0FFD0h
	MOV  A,C
	CPI  0C3h
	JNZ  freepg
	LXI  H,0D3FFh     ;цель перехода должна быть внутри страницы драйвера
	XRA  A
	CALL 0FFD0h
	MOV  A,C
	CPI  0D4h         ;ниже 0D4h - переход мимо xpage, это не DSP3
	JC   freepg
	CPI  0E8h         ;выше конца страницы (тело кончается у 0E7FDh) - тоже не он
	JNC  freepg
dspAct:CALL restwin   ;DSP3 уже установлен - уйти без правок
	LXI  D,msgSame
	JMP  msgout

freepg:	LXI  H,trWrite    ;свободно или Cursor: переносить тело трамплином с записью
	LXI  D,0FFD0h
	MVI  B,trWriteLen
	CALL cpblock
	LXI  D,bodyBegin  ;тело в файле идёт сразу за загрузчиком
	LXI  H,0D3FDh
	LXI  B,BodyLen
movdsp:LDAX D         ;байт тела -> C, запись трамплином в основную страницу
	PUSH B
	MOV  C,A
	XRA  A
	CALL 0FFD0h
	POP  B
	INX  D
	INX  H
	DCX  B
	MOV  A,B
	ORA  C
	JNZ  movdsp
	LXI  H,trBack     ;трамплины постоянного действия: вход в тело и возврат в CP/M
	LXI  D,0FFD0h
	MVI  B,trCallLen
	CALL cpblock
	LXI  H,0h         ;штатный стек сохраняется: тело станет работать своим
	DAD  SP
	SHLD usps
	LXI  SP,0D2FFh
	JMP  0FFD7h

cpblock:MOV A,M       ;B байтов из (HL) в (DE); окно обмена само по этим адресам
	STAX D
	INX  H
	INX  D
	DCR  B
	JNZ  cpblock
	RET

oldAct:CALL restwin   ;в странице xpage уже чужой драйвер - не вставать
	LXI  D,msgOld
msgout:	MVI  C,9h
	CALL 5h
	JMP  warmboot

backcpm:LHLD usps     ;вернуть стек CP/M, затем её страницу и окно обмена
	SPHL
	CALL restwin
	JMP  warmboot

restwin:LXI  H,buf    ;вернуть окно обмена так, как оно досталось нам
	LXI  D,0FFD0h
	MVI  B,bufLen
	CALL cpblock
	RET

trBack:	XRA  A          ;0FFD0h: возврат в CP/M - вернуть ей её страницу
	STA  pFD
	JMP  backcpm
trBody: STA  pFC        ;0FFD7h: вход в тело драйвера - основная страница, там 0D3FDh
	JMP  0D3FDh
trCallEnd EQU $

trRead: STA  pFC        ;прочитать байт основной страницы по HL
	MOV  C,M
	STA  pFD
	RET
trReadEnd EQU $

trWrite:STA  pFC        ;записать C в байт основной страницы по HL
	MOV  M,C
	STA  pFD
	RET
trWriteEnd EQU $

msgOld:	DB   '            '
	DB   'Уже активна старая версия ',8Ah,' DSP.COM ',8Ah
	DB   ' !!!$'
msgSame:DB   '             '
	DB   'Программа ',8Ah,' DSP3.XXX.COM ',8Ah,' уже активна !!!$'

sigRef:	DB   'DSP5'      ;явный признак установленного DSP3, читается по SigOrg

buf:	DB   'AVShAVShAVShAVSh'
bufEnd:	EQU  $

usps:	DW   warmboot;0000h

bufLen:	EQU  bufEnd-buf
trCallLen EQU trCallEnd-trBack
trReadLen EQU trReadEnd-trRead
trWriteLen EQU trWriteEnd-trWrite

warmboot EQU 0000h;   "Горячий" перезапуск CP/M после запуска DSP.
bodyBegin EQU usps+2h; Модуль DSP размещен сразу после boot.
BodyLen:EQU  5173d;   Длина модуля DSP (её печатает Dsp3SelfTest).
SigLen EQU 4d;        ;Длина явного признака установленного драйвера.
SigOrg EQU 0D3FDh+BodyLen-SigLen;Адрес признака в основной странице.
pFC:	EQU  0FFFCh
pFD:	EQU  0FFFDh

	END

; --- конец исходника ассемблера RAMFOS ---
