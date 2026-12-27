"""Link pre-segmented QuPath objects with Trackastra, independently per movie."""
from pathlib import Path
import os,sys,json,datetime,zipfile,csv,math
from collections import Counter,defaultdict

from models import load_model, verify_model

p=Path(sys.argv[1])
settings=json.loads(p.read_text(encoding="utf-8"))
folder=p.parent
model_root=Path(settings["root"])
model_name=settings["model"]
verify_model(model_root/model_name)
import dask.array as da
import numpy as np
from PIL import Image,ImageDraw
from streaming import normalize_sequence,retain_unlinked_instances
from importlib.metadata import version

def movie(images,points,dest):
    nt,h,w=images.shape
    scale=min(1.,420/max(h,w),math.sqrt(19000000/(h*w*nt)))
    size=(max(1,round(w*scale)),max(1,round(h*scale)))
    lo,hi=np.percentile(images[:,::4,::4],[1,99.95])
    colors=['#ffc857','#54efcf','#ff7e95','#7ad6ff','#de94ff','#f2f47d']
    history=defaultdict(list)
    def frames():
        for t in range(nt):
            arr=np.clip((images[t]-lo)*(193/max(hi-lo,1e-6)),0,193).astype('uint8')
            frame=Image.fromarray(arr).resize(size).convert('RGB')
            draw=ImageDraw.Draw(frame)
            for tid,x,y in points[t]:
                color=colors[(tid-1)%len(colors)]
                line=history[tid]
                line.append((x*scale,y*scale))
                if len(line)>10:line.pop(0)
                if len(line)>1:draw.line(line,fill=color,width=1)
                a,b=line[-1]
                draw.ellipse((a-1,b-1,a+1,b+1),fill=color)
            draw.rectangle((0,0,85,14),fill='#102f2a')
            draw.text((3,1),f'T {t+1} / {nt}',fill='white')
            if t==nt//2:frame.save(dest.with_suffix(".png"))
            yield frame
    it=frames()
    next(it).save(dest,save_all=True,append_images=it,duration=max(90,min(400,13000//nt)),loop=0,optimize=False)

def quality(sub, values, counts, parent, nt, pixel):
    # All exported frames use the one-based numbering of tracks.csv.
    per_frame = np.array([row[8] for row in values if math.isfinite(row[8])])
    median = float(np.median(per_frame)) if len(per_frame) else 0
    mad = float(np.median(np.abs(per_frame - median))) if len(per_frame) else 0
    threshold = max(2 * pixel, 3 * median, median + 5 * 1.4826 * mad)
    last = {}
    divisions = set(parent.values())
    events = []
    def flag(row, event):
        events.append([row[1], row[3], event, row[5], row[6],
                       row[8] if math.isfinite(row[8]) else '', threshold])
    for row in values:
        tid = row[1]
        previous = last.get(tid)
        if previous is not None and row[3] > previous[3] + 1:
            flag(row, 'Gap')
        if row[8] > threshold:
            flag(row, 'Large jump')
        last[tid] = row
    for tid, row in last.items():
        if counts[tid] <= 3:
            flag(row, 'Short track')
        if row[3] < nt and tid not in divisions:
            flag(row, 'Early end')
    with (sub / 'track-quality.csv').open('w', newline='') as f:
        writer = csv.writer(f)
        writer.writerow(['Track ID','Frame','Review','X um','Y um','Speed um per frame','Jump threshold um per frame'])
        writer.writerows(sorted(events, key=lambda x: (x[1], x[0])))
    totals = Counter(row[2] for row in events)
    summary = dict(tracks=len(counts), short=totals['Short track'], early=totals['Early end'],
                   gaps=totals['Gap'], jumps=totals['Large jump'], threshold=threshold)
    (sub / 'track-quality.json').write_text(json.dumps(summary), encoding='utf-8')
    return f"{summary['short']} short (≤3 frames), {summary['early']} early ends excluding divisions, {summary['gaps']} gaps, {summary['jumps']} jumps above {threshold:.3g} µm/frame. Review flags can also reflect real motion or exits."


def process(job,idx,net):
    nt,h,w=job['shape']
    sub=folder/str(idx)
    images=np.memmap(sub/'frames.bin',dtype='<f4',mode='r',shape=(nt,h,w))
    masks=np.memmap(sub/'labels.bin',dtype='<u2',mode='r',shape=(nt,h,w))
    with (sub/'objects.csv').open() as f:
        rows={(int(t),int(label)):(int(index),float(x),float(y)) for t,label,index,x,y in csv.reader(f)}
    if not rows:raise ValueError("No detections in "+job['name'])
    a=da.from_array(images,chunks=(1,h,w),name=False)
    m=da.from_array(masks,chunks=(1,h,w),name=False)
    import networkx as nx
    graph=nx.DiGraph()
    if len(set(t for t,_ in rows))>=2:
        graph,_=net.track(normalize_sequence(a),m,normalize_imgs=False,mode=settings["mode"],n_workers=0,batch_size=1)
        retain_unlinked_instances(graph,masks)
    edges={}
    def key(n):
        node=graph.nodes[n]
        return int(node['time']),int(node['label'])
    for u,v in graph.edges:
        if graph.out_degree(u)>2 or graph.in_degree(v)>1 or key(v)[0]<=key(u)[0]:
            raise ValueError("Invalid tracking graph")
        edges[key(v)]=key(u)
    children=Counter(edges.values())
    ids={};parent={};points=defaultdict(list);counts=Counter()
    values=[];lengths=defaultdict(float)
    frames=job['seconds']
    calibrated=len(frames)==nt and all(b>a for a,b in zip(frames,frames[1:]))
    for k in sorted(rows):
        t,label=k
        n,x,y=rows[k]
        pred=edges.get(k)
        if pred is None or children[pred]>1:
            tid=len(parent)+1
            parent[tid]=0 if pred is None else ids[pred]
        else:tid=ids[pred]
        ids[k]=tid
        points[t].append((tid,x,y));counts[tid]+=1
        sec=frames[t]-frames[0] if calibrated else math.nan
        step=direction=rate=perframe=math.nan
        if pred is not None and tid==ids[pred]:
            _,px,py=rows[pred]
            dx=(x-px)*job['sx'];dy=(py-y)*job['sy']
            step=math.hypot(dx,dy)
            lengths[tid]+=step
            if step>0:direction=math.degrees(math.atan2(dy,dx))
            perframe=step/(t-pred[0])
            if calibrated:rate=step*60/(frames[t]-frames[pred[0]])
        values.append([n,tid,parent[tid],t+1,sec,x*job['sx'],y*job['sy'],step,perframe,rate,direction])
    with (sub/'tracks.csv').open('w',newline='') as f:
        writer=csv.writer(f)
        writer.writerow(['Index','Track ID','Parent ID','Frame','Time s','X um','Y um','Step um','Speed um per frame','Speed um per min','Direction deg','Track frames','Path um'])
        for row in values:writer.writerow(row+[counts[row[1]],lengths[row[1]]])
    with (sub/'counts.csv').open('w',newline='') as f:
        writer=csv.writer(f);writer.writerow(['Frame','Time s','Objects'])
        for t in range(nt):writer.writerow([t+1,frames[t]-frames[0] if calibrated else '',len(points[t])])
    qc = quality(sub, values, counts, parent, nt, max(job['sx'], job['sy']))
    if settings['movie']:movie(images,points,sub/'tracks.gif')
    return f"{job['name']} · {len(rows)} detections, {len(parent)} tracks including {sum(n==1 for n in counts.values())} singletons · {qc}"

if __name__=='__main__':
    started=datetime.datetime.now(datetime.timezone.utc).isoformat()
    net=load_model(model_name,model_root,settings['device'])
    if settings.get('validate'):print('Trackastra ready');sys.exit(0)
    items=[];summary=[]
    with zipfile.ZipFile(folder/'analysis.zip','x',compression=zipfile.ZIP_DEFLATED) as z:
        for i,job in enumerate(settings['jobs']):
            summary.append(process(job,i,net))
            for file,kind,title in [('counts.csv','table','Frame counts'),('tracks.csv','table','Tracks'),('track-quality.csv','table','Track quality'),('tracks.png','image','Track overlay'),('tracks.gif','movie','Tracks')]:
                src=folder/str(i)/file
                if not src.is_file():continue
                target=f'results/{i}/{file}'
                z.write(src,target)
                items.append(dict(kind=kind,title=job['name']+' · '+title,path=target))
        z.writestr('request.json',json.dumps({'sources':{},'input_label':'Trackastra · '+str(len(settings['jobs']))+' time series','tracking':{k:v for k,v in settings.items() if k!='root'}}))
        z.writestr('script.py','# Trackastra results generated by the CI Trackastra extension.\n')
        z.writestr('text.txt','\n'.join(summary))
        z.writestr('run.json',json.dumps(dict(version=1,exit_code=0,language='PYTHON',runtime_version='Trackastra '+version('trackastra'),started_at=started,artifacts=items)))
    print('\n'.join(summary))
