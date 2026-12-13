# EXP-190 #1257 후보 C2(nori) 하네스용 OpenSearch 이미지: 공식 2.19.1 이미지에 analysis-nori plugin 만 얹는다.
# 공식 이미지의 plugins 디렉터리에는 analysis-nori 가 없다(이 저장소에서 직접 확인).
#   docker build -t atlas-opensearch-nori:2.19.1 -f opensearch-nori.Dockerfile .
#   EV_OPENSEARCH_IMAGE=atlas-opensearch-nori:2.19.1 로 compose.b.yaml 의 opensearch 이미지를 바꾼다.
FROM opensearchproject/opensearch:2.19.1
RUN /usr/share/opensearch/bin/opensearch-plugin install --batch analysis-nori
