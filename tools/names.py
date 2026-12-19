"""Readable spelling for names that a source writes in capitals: KADIKÖY İSKELE -> Kadıköy İskele."""
import re

# Abbreviations that are read letter by letter or as a brand. Words without a vowel count as one too.
CAPITALS = set("""İSKİ İBB İETT TOKİ İDO İTÜ YTÜ İÜ İMKB TEM OYAK NATO İMES DES OTİM MEB İSTOÇ İGDAŞ BEDAŞ TEDAŞ
    TÜYAP İHL DSİ DHMİ TEİAŞ AVM TÜBİTAK MESA İKSV GOSB İSTAÇ AKOM TCDD TRT İTO İSO ÖSYM AŞTİ TÜVTÜRK İSMEK""".split())
SHORTENED = {"DR", "HZ", "ŞHT", "MRK", "KMP", "SK", "SN", "CD", "MH", "BLV", "BLK", "HST", "ST", "KRK", "ŞB"}
SMALL = {"VE", "İLE"}
LINKS = {"I", "İ", "U", "Ü", "UL", "ÜL", "ÜS", "ÜD", "ÜN"}  # KAPTAN-I DERYA -> Kaptan-ı Derya


def lower(text):
    return text.replace("İ", "i").replace("I", "ı").lower()


def tidy(text):
    """Capital first letters only. Text that already has small letters is left alone."""
    text = re.sub(r"\s+", " ", text)
    if not text.isupper():
        return text

    def word(m):
        w, before = m[0], text[:m.start()]
        if (re.search(r"\w-$", before) and w in LINKS) or before[-1:] in ("'", "’"):
            return lower(w)
        if w in SMALL and before.strip():
            return lower(w)
        if w in CAPITALS or re.fullmatch("[IVX]{2,}", w):
            return w
        if w not in SHORTENED and not re.search("[AEIİOÖUÜÂÎÛ]", w):
            return w
        return w[0] + lower(w[1:])

    return re.sub(r"[^\W\d_]+", word, text)
