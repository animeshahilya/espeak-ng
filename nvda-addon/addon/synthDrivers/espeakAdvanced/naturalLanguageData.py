# eSpeak NG Advanced for NVDA: letters and words that tell languages of one script apart.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""The tables of Android's LanguageRuns and LatinLanguageDetector, which say why each entry is there.

testNaturalUnit.py checks that they are still the same.
"""

# script: (counts only when no other one matched, language, letters)
LETTERS = {
	"Cyrl": (
		(False, "uk", "їєґ"),
		(False, "be", "ў"),
		(False, "sr", "ђћјљњџ"),
		(False, "mk", "ѓќѕјљњџ"),
		(False, "kk", "әғқңөұүһ"),
		(False, "tt", "әөүҗңһ"),
		(False, "ba", "ҙҫҡғәөүңһ"),
		(False, "tg", "ғӣқӯҳҷ"),
		(True, "uk", "і"),
		(True, "be", "і"),
		(True, "ru", "ыэъё"),
	),
	"Arab": (
		(False, "ur", "ٹڈڑںےۓہھ"),
		(False, "ps", "ټډړښږځڅۍې"),
		(False, "sd", "ٻڀٺٽٿڃڄڇڊڌڍڏڙڦڱڳ"),
		(False, "ckb", "ڵۆێڕە"),
		(False, "ug", "ۈۋۇېەڭ"),
		(True, "fa", "یکپچژگ"),
		(True, "ar", "ةيكى"),
	),
	"Beng": (
		(False, "as", "ৰৱ"),
		(True, "bn", "র"),
	),
}
# Letters a language never writes.
NOT_WRITTEN = {
	"uk": "ыэъё",
	"be": "ищъ",
	"sr": "йщъыьэюяёєїі",
	"mk": "йщъыьэюяёєїі",
	"ru": "іїєґўђћјљњџѓќѕәғқңөұүһҗҙҫҡӣӯҳҷ",
	"as": "র",
	"bn": "ৰৱ",
	"ckb": "ةيكىثذضظأإًٌٍَُِّْ",
}
# Common words only one language of a pair uses.
WORDS = {
	"uk": frozenset((
		"як що це ця цей ми ви вона воно вони його йому мене але або щоб тому чому дуже вже ще теж також буде була "
		"було був можна добре дякую будь ласка звичайно ось нема хто куди завжди котра котрий робити робиш роблю "
		"бачу гарна гарний гарно звати кохаю година тиждень ранок мова мову чекати"
	).split()),
	"ru": frozenset((
		"как что это этот он она оно они его ему меня мне тебя но или если чтобы потому почему когда где очень уже "
		"тоже также будет была было можно нужно хорошо спасибо пожалуйста конечно да нет вот сейчас всегда никогда "
		"кто куда сколько который которая делать делаешь делаю вижу говорю красивая красивый зовут неделя год утро "
		"вечер ночь язык привет пока сегодня здравствуйте свидания ждать"
	).split()),
	"ar": frozenset((
		"نعم هل قد مع عن لقد لم لن"
	).split()),
	"fa": frozenset((
		"که را خیلی چه هست هستم نیست برای"
	).split()),
	"ckb": frozenset((
		"سوپاس باش باشم باشی چی کوا"
	).split()),
}
# Common words of the languages written in Latin letters.
LATIN = {
	"en": frozenset((
		"the and of to is are was were in on at for with this that it you i my your not have has be from or by we "
		"they he she a an what how will can"
	).split()),
	"de": frozenset((
		"der die das des ein eine einer einem einen eines und oder aber nicht ich wir sie ist sind nach fuer für "
		"auch dass wenn doch haben danke bitte wie geht dir sehr guten morgen mich noch"
	).split()),
	"fr": frozenset((
		"le la les du un une avec pour dans sous nous vous ils elles mais cette sont merci tres très chez tout "
		"tous faire bien votre notre beaucoup aussi"
	).split()),
	"es": frozenset((
		"el la los las un una unos unas del por para pero este esta estos estas como bien muy gracias hacer todos "
		"estoy está están estan hola amigo amiga es hasta"
	).split()),
	"it": frozenset((
		"il gli un uno una del della dei delle per tuo senza questo questa anche molto sono grazie tutto tutti "
		"perche perché ciao bene quando cosa mille"
	).split()),
	"pt": frozenset((
		"uma dos das com para por este esta estes estas muito mais obrigado obrigada voce você tudo todos estou "
		"está estao estão fazer bom nao não"
	).split()),
	"nl": frozenset((
		"het een van niet ik wij jullie zijn voor maar ook nog wel dank bedankt goed graag alstublieft deze waar "
		"wat waarom bent hebben heeft naar uit dat zo goedemorgen fijn"
	).split()),
	"pl": frozenset((
		"nie jest się że jak ale czy dla przez jestem dziękuję proszę bardzo też już mam może który która dzień "
		"dobry cześć jesteś gdzie kiedy dlaczego teraz tylko jeszcze wiem"
	).split()),
	"tr": frozenset((
		"ve bir bu için ile çok teşekkür ederim teşekkürler merhaba nasıl nasılsın değil ben sen yok ama gibi daha "
		"evet hayır şey olarak şimdi neden nerede güzel iyi lütfen misin"
	).split()),
	"id": frozenset((
		"dan yang ini itu dengan untuk tidak saya kamu terima kasih apa akan sudah bisa juga dari selamat pagi "
		"bagaimana kabar baik sekarang kenapa tolong sangat tahu mana"
	).split()),
	"ku": frozenset((
		"û ê jî ji bi li ku ev ew ez hûn çi çima çawa kî kengê erê belê heye hene nîne bû dibe nabe dike dikim "
		"dikin dikarim dixwazim wê wî vê vî gelek pir spas silav rojbaş baş xweş xwe hev niha lê heta piştî berî "
		"tiştek tişt kurdî zimanê gelo bila bê dema çend"
	).split()),
}
# English words of the list that the language writes too.
ALSO_ENGLISH = {
	"de": frozenset((
		"in an was will at i a"
	).split()),
	"fr": frozenset((
		"on a or an i at"
	).split()),
	"es": frozenset((
		"a he has i an"
	).split()),
	"it": frozenset((
		"a i in or at"
	).split()),
	"pt": frozenset((
		"a i at an"
	).split()),
	"nl": frozenset((
		"in is was we of on he an a i at can"
	).split()),
	"pl": frozenset((
		"a i to on by we my was at in"
	).split()),
	"tr": frozenset((
		"on an at in it and a i is"
	).split()),
	"id": frozenset((
		"a i an at be of is"
	).split()),
	"ku": frozenset((
		"an a i in we he on at to be or"
	).split()),
}
