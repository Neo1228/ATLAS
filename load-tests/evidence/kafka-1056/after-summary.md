| condition | n | passed | events produced (per run) | in topic, distinct (per run) | lost (sum, max) | duplicates min / median / max | max copies | first-delivery violations (sum) | redelivered after higher min / median / max | cursor moved while down (max) | drain s after recovery min / median / max |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| pause20 | 3 | 3 | 2000 / 2000 / 2000 | 2000 / 2000 / 2000 | 0, 0 | 108 / 108 / 108 | 3 | 0 | 30 / 30 / 34 | 0 | 0.7 / 0.8 / 0.8 |

| condition | n | application log lines min / median / max | per-record producer error lines min / median / max | relay failed WARN lines min / median / max |
| --- | --- | --- | --- | --- |
| pause20 | 3 | 34 / 35 / 280 | 0 / 0 / 0 | 1 / 2 / 2 |
