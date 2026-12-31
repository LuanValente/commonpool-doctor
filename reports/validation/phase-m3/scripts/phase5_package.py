import shutil
import sys
from pathlib import Path

# Monta os pacotes cegos da Fase 5 a partir dos artefatos neutros (case-XX).
# O pacote contem somente evidencias: recording.jfr + 3 thread dumps + README.
# A chave pacote->cenario fica em expected/phase5-key.json e NAO e lida aqui.
ROOT = Path(__file__).resolve().parents[4]
M3 = ROOT / "reports" / "validation" / "phase-m3"
SRC = M3 / "artifacts"
OUT = SRC / "phase5" / "packages"

CASES = ["case-01", "case-02", "case-03", "case-04", "case-05", "case-06"]
DUMPS = [("dump-6.txt", "thread-dump-1.txt"),
         ("dump-16.txt", "thread-dump-2.txt"),
         ("dump-26.txt", "thread-dump-3.txt")]

README = """Incidente em uma aplicacao Spring Boot (Java 21) que usa ForkJoinPool.commonPool.
Evidencias coletadas durante a carga:
- recording.jfr: gravacao JFR da janela do incidente (eventos JDK e eventos custom dev.commonpooldoctor.*)
- thread-dump-1.txt, thread-dump-2.txt, thread-dump-3.txt: tres thread dumps (jcmd Thread.print)
Nao ha logs da aplicacao neste pacote.
"""

def main():
    OUT.mkdir(parents=True, exist_ok=True)
    for case in CASES:
        src = SRC / case
        dst = OUT / case
        if dst.exists():
            shutil.rmtree(dst)
        dst.mkdir(parents=True)
        if not (src / "agent.jfr").exists():
            print("MISSING", case, "agent.jfr")
            return 1
        shutil.copy2(src / "agent.jfr", dst / "recording.jfr")
        for old, new in DUMPS:
            p = src / old
            if not p.exists():
                print("MISSING", case, old)
                return 1
            shutil.copy2(p, dst / new)
        (dst / "README.txt").write_text(README, encoding="utf-8")
        print("PACKAGED", case)
    return 0

if __name__ == "__main__":
    sys.exit(main())
