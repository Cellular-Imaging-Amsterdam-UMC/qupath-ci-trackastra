import json, tempfile, subprocess, sys
from pathlib import Path
import numpy as np
import csv

script=Path(__file__).resolve().parents[1]/"src/main/resources/qupath/ext/citrack/link.py"
with tempfile.TemporaryDirectory() as work:
    root=Path(work)
    sub=root/"0"
    sub.mkdir()
    labels=np.zeros((12,96,96),dtype="<u2")
    with (sub/"objects.csv").open("w",newline="") as file:
        writer=csv.writer(file)
        for t in range(12):
            labels[t,20:30,20+t:30+t]=1
            writer.writerow([t,1,t,25+t,25])
    labels.tofile(sub/"labels.bin")
    labels.astype("<f4").tofile(sub/"frames.bin")
    job=dict(shape=list(labels.shape),sx=.5,sy=.25,name="Test",seconds=[30*i for i in range(12)])
    req=root/"request.json"
    req.write_text(json.dumps(dict(jobs=[job],root=str(Path(sys.argv[1]).resolve()),model="general_2d",channel=1,device="cpu",mode="greedy_nodiv",movie=True)))
    subprocess.run([sys.executable,"-B",str(script),str(req)],check=True)
    with (sub/"tracks.csv").open() as f:
        rows=list(csv.DictReader(f))
    assert len(rows)==12 and len({row['Track ID'] for row in rows})==1
    assert float(rows[-1]['Speed um per min'])==1 and float(rows[-1]['Direction deg'])==0
    assert (root/"analysis.zip").is_file() and (sub/"tracks.gif").is_file()
    print("TRACKASTRA_SMOKE_OK")
