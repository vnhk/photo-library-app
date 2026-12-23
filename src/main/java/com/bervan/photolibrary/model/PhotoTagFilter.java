package com.bervan.photolibrary.model;

import java.util.Collection;
import java.util.List;

public record PhotoTagFilter(List<String> tags, Match match) {
    public enum Match { ALL, ANY }

    public PhotoTagFilter {
        tags = tags == null ? List.of() : tags.stream().filter(tag -> tag != null && !tag.isBlank()).toList();
    }

    public boolean matches(Collection<String> photoTags) {
        if (tags.isEmpty()) return true;
        if (photoTags == null || photoTags.isEmpty()) return false;
        for (String tag : tags) {
            boolean found = photoTags.stream().anyMatch(tag::equalsIgnoreCase);
            if (match == Match.ANY && found) return true;
            if (match == Match.ALL && !found) return false;
        }
        return match == Match.ALL;
    }
}
