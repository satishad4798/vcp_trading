"""NSE Sector / Industry mapping & Sector Index lookup for Forensic Attribution."""
from __future__ import annotations

import sqlite3
from datetime import datetime

SECTOR_TO_INDEX: dict[str, str] = {
    "IT": "^CNXIT",
    "BANK": "^NSEBANK",
    "FINANCE": "^CNXFIN",
    "AUTO": "^CNXAUTO",
    "PHARMA": "^CNXPHARMA",
    "HEALTHCARE": "^CNXPHARMA",
    "METAL": "^CNXMETAL",
    "ENERGY": "^CNXENERGY",
    "FMCG": "^CNXFMCG",
    "REALTY": "^CNXREALTY",
    "INFRA": "^CNXINFRA",
    "DEFENCE": "^CNXINFRA",
    "CONSUMER": "^CNXFMCG",
    "CHEMICALS": "^NSEI",
    "BROAD": "^NSEI",
}

SECTOR_MACRO_KEYWORDS: dict[str, tuple[str, ...]] = {
    "IT": ("ai bubble", "ai ", "tech", "software", "nasdaq", "it sector", "us visa", "h1b", "outsourc"),
    "BANK": ("rbi", "repo rate", "liquidity", "npa", "banking", "credit growth", "lending"),
    "FINANCE": ("rbi", "repo rate", "nbfc", "lending", "sebi", "margin", "credit"),
    "AUTO": ("auto", "ev ", "vehicle", "gst", "emission", "steel price"),
    "PHARMA": ("usfda", "fda", "pharma", "drug", "tariff", "healthcare", "hospital"),
    "HEALTHCARE": ("hospital", "healthcare", "pharma", "insurance", "regulator"),
    "METAL": ("steel", "metal", "china", "dumping", "tariff", "ore", "aluminium"),
    "ENERGY": ("crude", "oil", "opec", "war", "middle east", "power", "windfall", "gas"),
    "DEFENCE": ("defence", "defense", "war", "border", "mod ", "order book", "export ban"),
    "INFRA": ("budget", "capex", "infra", "highway", "railway", "power", "tariff"),
    "FMCG": ("monsoon", "inflation", "gst", "rural", "fmcg", "excise"),
    "REALTY": ("rbi", "repo rate", "realty", "housing", "stamp duty"),
    "CHEMICALS": ("china", "chemical", "crude", "dumping", "tariff"),
}

COMMON_SYMBOL_SECTORS: dict[str, str] = {
    "TCS": "IT", "INFY": "IT", "WIPRO": "IT", "HCLTECH": "IT", "TECHM": "IT",
    "COFORGE": "IT", "PERSISTENT": "IT", "KPITTECH": "IT", "LTTS": "IT", "MPHASIS": "IT",
    "CYIENT": "IT", "TATAELXSI": "IT", "BSOFT": "IT",
    "HDFCBANK": "BANK", "ICICIBANK": "BANK", "SBIN": "BANK", "AXISBANK": "BANK",
    "KOTAKBANK": "BANK", "INDUSINDBK": "BANK", "FEDERALBNK": "BANK", "BANKBARODA": "BANK",
    "PNB": "BANK", "IDFCFIRSTB": "BANK", "AUBANK": "BANK", "CANBK": "BANK",
    "BAJFINANCE": "FINANCE", "BAJAJFINSV": "FINANCE", "CHOLAFIN": "FINANCE", "SUNDARMFIN": "FINANCE",
    "LTF": "FINANCE", "SHRIRAMFIN": "FINANCE", "MUTHOOTFIN": "FINANCE", "PFC": "FINANCE", "RECLTD": "FINANCE",
    "SUNPHARMA": "PHARMA", "CIPLA": "PHARMA", "DRREDDY": "PHARMA", "DIVISLAB": "PHARMA",
    "LUPIN": "PHARMA", "AUROPHARMA": "PHARMA", "TORNTPHARM": "PHARMA", "GLENMARK": "PHARMA",
    "SAKAR": "PHARMA", "MANIPALHOS": "HEALTHCARE", "KIMS": "HEALTHCARE", "APOLLOHOSP": "HEALTHCARE",
    "MAXHEALTH": "HEALTHCARE", "MEDANTA": "HEALTHCARE",
    "MARUTI": "AUTO", "TATAMOTORS": "AUTO", "M&M": "AUTO", "BAJAJ-AUTO": "AUTO",
    "EICHERMOT": "AUTO", "TVSMOTOR": "AUTO", "HEROMOTOCO": "AUTO", "ASHOKLEY": "AUTO", "BHARATFORG": "AUTO",
    "TATASTEEL": "METAL", "JSWSTEEL": "METAL", "HINDALCO": "METAL", "VEDL": "METAL",
    "JINDALSTEL": "METAL", "SAIL": "METAL", "NMDC": "METAL",
    "RELIANCE": "ENERGY", "ONGC": "ENERGY", "NTPC": "ENERGY", "POWERGRID": "ENERGY",
    "TATAPOWER": "ENERGY", "BPCL": "ENERGY", "IOC": "ENERGY", "GAIL": "ENERGY",
    "HAL": "DEFENCE", "BEL": "DEFENCE", "MAZDOCK": "DEFENCE", "COCHINSHIP": "DEFENCE",
    "GRSE": "DEFENCE", "BDL": "DEFENCE", "SOLARINDS": "DEFENCE", "DATAPATTNS": "DEFENCE",
    "AZAD": "DEFENCE", "ASTRAMICRO": "DEFENCE", "CYIENTDLM": "DEFENCE", "PARAS": "DEFENCE",
    "LT": "INFRA", "SIEMENS": "INFRA", "ABB": "INFRA", "CGPOWER": "INFRA",
    "CUMMINSIND": "INFRA", "MARINE": "INFRA", "THERMAX": "INFRA", "ENGINERSIN": "INFRA",
    "AEGISLOG": "ENERGY", "WHEELS": "AUTO", "ASKAUTOLTD": "AUTO", "GABRIEL": "AUTO",
    "MBAPL": "CHEMICALS", "FCL": "CHEMICALS", "TATVA": "CHEMICALS", "DEEPAKNTR": "CHEMICALS",
    "RADICO": "FMCG", "UNITDSPR": "FMCG", "SKYGOLD": "CONSUMER", "ARVIND": "CONSUMER",
    "SUNFLAG": "METAL",
    "ITC": "FMCG", "HINDUNILVR": "FMCG", "NESTLEIND": "FMCG", "BRITANNIA": "FMCG",
    "TITAN": "CONSUMER", "TRENT": "CONSUMER", "DIXON": "CONSUMER", "ASIANPAINT": "CONSUMER",
    "DLF": "REALTY", "GODREJPROP": "REALTY", "OBEROIRLTY": "REALTY", "PRESTIGE": "REALTY",
    "LODHA": "REALTY", "BLSE": "FINANCE",
}

_NAME_HINTS: tuple[tuple[tuple[str, ...], str], ...] = (
    (("software", "infotech", "tech", "digital", "systems"), "IT"),
    (("bank",), "BANK"),
    (("finance", "finserv", "capital", "housing fin", "credit"), "FINANCE"),
    (("pharma", "laborator", "biotech", "med", "healthcare", "hospital"), "PHARMA"),
    (("auto", "motor", "tyre", "tractor", "wheel"), "AUTO"),
    (("steel", "metal", "alumin", "copper", "mining", "iron"), "METAL"),
    (("power", "energy", "petro", "oil", "gas", "solar", "logistics", "terminal"), "ENERGY"),
    (("defence", "defense", "aerospace", "ship", "dynamics", "microwave", "radar"), "DEFENCE"),
    (("realty", "estate", "infra", "construct", "engineering", "electric"), "INFRA"),
    (("chem", "fertil", "agro", "fineotex"), "CHEMICALS"),
    (("fmcg", "food", "beverag", "consumer", "spirit", "distill", "jewel", "gold", "textile"), "FMCG"),
)


def _infer_sector_from_name(name: str) -> str:
    low = (name or "").lower()
    if not low:
        return ""
    for kws, sec in _NAME_HINTS:
        if any(k in low for k in kws):
            return sec
    return ""


def resolve_symbol_sector(conn: sqlite3.Connection, symbol: str) -> tuple[str, str]:
    """Return (sector_tag, sector_index_symbol) for NSE equity, caching into symbol_meta."""
    sym = (symbol or "").replace(".NS", "").replace(".BO", "").strip().upper()
    if not sym:
        return "BROAD", "^NSEI"

    company_name = ""
    try:
        row = conn.execute("SELECT company_name, sector FROM symbol_meta WHERE symbol=?", (sym,)).fetchone()
        if row:
            company_name = (row["company_name"] if hasattr(row, "keys") else row[0]) or ""
            sec = ((row["sector"] if hasattr(row, "keys") else row[1]) or "").strip().upper()
            if sec and sec != "BROAD":
                return sec, SECTOR_TO_INDEX.get(sec, "^NSEI")
    except sqlite3.OperationalError:
        pass

    sec = COMMON_SYMBOL_SECTORS.get(sym, "")
    if not sec and company_name:
        sec = _infer_sector_from_name(company_name)
    if not sec:
        sec = "BROAD"

    try:
        conn.execute(
            """INSERT INTO symbol_meta (symbol, company_name, sector, updated_at)
               VALUES (?, ?, ?, ?)
               ON CONFLICT(symbol) DO UPDATE SET sector=CASE WHEN COALESCE(sector,'')='' OR UPPER(sector)='BROAD' THEN excluded.sector ELSE sector END,
               updated_at=excluded.updated_at""",
            (sym, company_name, sec, datetime.now().isoformat(timespec="seconds")),
        )
    except sqlite3.OperationalError:
        pass
    return sec, SECTOR_TO_INDEX.get(sec, "^NSEI")


def macro_headline_matches_sector(title: str, sector: str) -> bool:
    low = (title or "").lower()
    if any(global_kw in low for global_kw in ("war ", "conflict", "missile", "sanction", "crude", "rbi", "repo rate", "sebi", "budget", "tariff", "ai bubble")):
        return True
    kws = SECTOR_MACRO_KEYWORDS.get(sector.upper(), ())
    return any(k in low for k in kws)
