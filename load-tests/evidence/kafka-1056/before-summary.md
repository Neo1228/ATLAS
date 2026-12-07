| condition | n | passed | events produced (per run) | in topic, distinct (per run) | lost (sum, max) | duplicates min / median / max | max copies | first-delivery violations (sum) | redelivered after higher min / median / max | cursor moved while down (max) | drain s after recovery min / median / max |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| pause20 | 3 | 3 | 2000 / 2000 / 2000 | 2000 / 2000 / 2000 | 0, 0 | 2 / 8 / 10 | 2 | 0 | 0 / 0 / 5 | 0 | 0.5 / 0.5 / 0.5 |

| condition | n | application log lines min / median / max | per-record producer error lines min / median / max | relay failed WARN lines min / median / max |
| --- | --- | --- | --- | --- |
| pause20 | 3 | 28 / 30 / 270 | 0 / 0 / 0 | 0 / 1 / 1 |
