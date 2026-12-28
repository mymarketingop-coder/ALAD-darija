import sys
from transformers import AutoTokenizer

tok = AutoTokenizer.from_pretrained("facebook/nllb-200-distilled-600M", src_lang="eng_Latn")
codes = {"en": "eng_Latn", "fr": "fra_Latn", "ar": "arb_Arab", "arz": "arz_Arab", "es": "spa_Latn",
         "de": "deu_Latn", "it": "ita_Latn", "tr": "tur_Latn", "pt": "por_Latn", "ru": "rus_Cyrl",
         "hi": "hin_Deva", "zh": "zho_Hans"}
print({k: tok.convert_tokens_to_ids(v) for k, v in codes.items()})
texts = [
    "Hello my friends, how are you today?",
    "I don't know what you want from me. Let's go home now.",
    "Aujourd'hui nous allons apprendre à préparer un bon café — très bon !",
    "No puedo venir mañana porque tengo mucho trabajo.",
    "مرحبا يا صديقي، كيف حالك؟",
    "  Prices: 25$ (50% off)...  ",
]
with open(sys.argv[1], "w", encoding="utf-8") as out:
    for text in texts:
        ids = tok(text, add_special_tokens=False)["input_ids"]
        out.write(text + "\t" + " ".join(map(str, ids)) + "\n")
