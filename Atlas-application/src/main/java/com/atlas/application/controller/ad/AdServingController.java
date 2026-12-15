package com.atlas.application.controller.ad;

import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.service.AdServingService;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AdServingController {
    private final AdServingService serving;

    public AdServingController(AdServingService serving) {
        this.serving = serving;
    }

    @PostMapping("/api/ad/openrtb2/bid")
    public ResponseEntity<AdResponse.OpenRtbBid> bid(@RequestBody AdRequest.OpenRtbBid request) {
        AdResponse.OpenRtbBid response = serving.bid(request);
        return response == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(response);
    }

    @PostMapping("/api/ad/auction-results")
    public List<AdResponse.BidOutcome> auctionResults(@RequestBody AdRequest.AuctionResults request) {
        return serving.applyAuctionResults(request);
    }

    @PostMapping("/api/ad/events")
    public AdResponse.EventResult event(@RequestBody AdRequest.Event request) {
        return serving.collectEvent(request);
    }
}
