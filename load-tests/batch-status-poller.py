#!/usr/bin/env python3
"""EXP-153 3부하의 batch status poller.

usage: python3 load-tests/batch-status-poller.py <compose-project> <run-dir> [seconds]

앱 컨테이너에서 internal token을 읽고, order-postgres에서 terminal workflow 1,000개를
조회해 5초마다 100개씩 POST /statuses로 보낸다. 결과는 `<run-dir>/batch-poll.json`.
"""
import json, subprocess, time, urllib.request, statistics, sys, os
project=sys.argv[1]; out=sys.argv[2]; seconds=int(sys.argv[3]) if len(sys.argv)>3 else 90
app=f'{project}-app-1'; pg=f'{project}-order-postgres-1'
def sh(args):
    return subprocess.check_output(args, text=True, stderr=subprocess.DEVNULL).strip()
token=sh(['docker','exec',app,'printenv','ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN'])
portline=sh(['docker','port',app,'8080/tcp'])
port=int(portline.splitlines()[0].rsplit(':',1)[1])
url=f'http://127.0.0.1:{port}/api/internal/order-inventory/reservations/statuses'
q="select workflow_id from order_inventory_reservation_workflow where workflow_state in ('RESERVED','FAILED','NEEDS_REVIEW') order by created_at limit 1000"
rows=[]; lat_all=[]; rounds=0; started=time.time(); next_at=started
while time.time()-started < seconds:
    now=time.time()
    if now < next_at:
        time.sleep(min(1, next_at-now)); continue
    next_at += 5
    try:
        ids=[x for x in sh(['docker','exec',pg,'psql','-At','-U','atlas','-d','atlas_order','-c',q]).splitlines() if x]
    except Exception as e:
        print('query-error',e,flush=True); continue
    if not ids:
        continue
    lat=[]; statuses={}; returned=0
    for i in range(0,len(ids),100):
        chunk=ids[i:i+100]
        body=json.dumps({'workflowIds':chunk}).encode()
        req=urllib.request.Request(url,data=body,method='POST',headers={'Content-Type':'application/json','X-Atlas-Service-Token':token})
        t=time.perf_counter()
        try:
            with urllib.request.urlopen(req,timeout=15) as r:
                data=json.loads(r.read()); statuses[str(r.status)]=statuses.get(str(r.status),0)+1
                returned+=len(data)
        except Exception as e:
            statuses['error']=statuses.get('error',0)+1
        lat.append((time.perf_counter()-t)*1000)
    lat_all.extend(lat); rounds+=1
    rec={'round':rounds,'ids':len(ids),'requests':len(lat),'returned':returned,'statuses':statuses,'p50_ms':round(statistics.median(lat),3) if lat else None,'max_ms':round(max(lat),3) if lat else None,'at':round(time.time(),3)}
    rows.append(rec); print(json.dumps(rec),flush=True)
json.dump({'records':rows,'latency_ms':lat_all},open(out+'/batch-poll.json','w'),indent=2)
print('done rounds',rounds,'file',out+'/batch-poll.json',flush=True)
