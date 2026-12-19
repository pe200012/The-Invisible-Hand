package com.fs.starfarer.api.campaign.listeners;

import com.fs.starfarer.api.campaign.econ.Industry;

public interface IndustryApplyListener {
    void reportIndustryAboutToBeApplied(Industry industry);
    void reportIndustryApplied(Industry industry);
}
