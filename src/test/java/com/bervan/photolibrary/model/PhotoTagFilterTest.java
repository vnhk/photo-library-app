package com.bervan.photolibrary.model;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static com.bervan.photolibrary.model.PhotoTagFilter.Match.*;
import static org.junit.jupiter.api.Assertions.*;

class PhotoTagFilterTest {
    @Test
    void allRequiresEveryTagIgnoringCase() {
        var filter = new PhotoTagFilter(List.of("Beach", "Travel"), ALL);
        assertTrue(filter.matches(Set.of("beach", "TRAVEL", "sun")));
        assertFalse(filter.matches(Set.of("beach")));
        assertFalse(filter.matches(null));
    }

    @Test
    void anyRequiresAtLeastOneExactTag() {
        var filter = new PhotoTagFilter(List.of("Beach", "Travel"), ANY);
        assertTrue(filter.matches(Set.of("travel")));
        assertTrue(filter.matches(Set.of("beach", "travel")));
        assertFalse(filter.matches(Set.of("traveler")));
        assertFalse(filter.matches(Set.of()));
    }

    @Test
    void noSelectionIncludesUntaggedPhotosAndSingleTagWorksInBothModes() {
        for (var mode : PhotoTagFilter.Match.values()) {
            assertTrue(new PhotoTagFilter(null, mode).matches(null));
            assertTrue(new PhotoTagFilter(List.of(" "), mode).matches(Set.of()));
            var filter = new PhotoTagFilter(List.of("Paris, France"), mode);
            assertTrue(filter.matches(Set.of("Paris, France")));
            assertFalse(filter.matches(Set.of("Paris", "France")));
        }
    }
}
