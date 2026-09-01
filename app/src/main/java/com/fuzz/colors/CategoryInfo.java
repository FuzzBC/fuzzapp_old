package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        CategoryInfo.java
 * Description: Metadata for a single settings CATEGORY SECTION (title + row
 *              container). Mirrors SettingInfo: defined once, as data, in
 *              on-screen order, in SettingsManager._populateCategories().
 *              Each entry is turned into one inflated item_settings_category
 *              section (title TextView + empty row container + separator
 *              line) by SettingsManager._buildCategorySections() - there is
 *              no hand-written <LinearLayout> block per category in
 *              activity_main.xml, same as settings rows no longer needing
 *              one hand-written block each.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class CategoryInfo {                                            // one settings-screen category section's metadata

    int id;                                                             // one of SettingInfo.CAT_* constants, used as lookup key into CAT_ContainerById
    String title;                                                       // section header text shown above this category's rows (e.g. "~ TV ~")
    String icon;                                                        // optional emoji shown left of the title header, null if none

    /**
     * Creates a category with no icon.
     *
     * @param id    One of the SettingInfo.CAT_* constants.
     * @param title Section header text shown above this category's rows.
     */
    public CategoryInfo(int id, String title) {                        // 2-arg constructor: id + title only
        this.id = id;                                                   // store category id
        this.title = title;                                             // store header text
        this.icon = null;                                               // no icon for this category
    }

    /**
     * Creates a category with an emoji icon.
     *
     * @param id    One of the SettingInfo.CAT_* constants.
     * @param title Section header text shown above this category's rows.
     * @param icon  Emoji shown left of the title header.
     */
    public CategoryInfo(int id, String title, String icon) {            // 3-arg constructor: id + title + icon
        this.id = id;                                                   // store category id
        this.title = title;                                             // store header text
        this.icon = icon;                                               // store icon emoji
    }

    /**
     * Returns this category's lookup id.
     *
     * @returns One of the SettingInfo.CAT_* constants.
     */
    public int id() { return id; }                                      // expose id field read-only

    /**
     * Returns this category's section header text.
     *
     * @returns The title string shown above the category's rows.
     */
    public String title() { return title; }                             // expose title field read-only

    /**
     * Returns this category's icon emoji, if any.
     *
     * @returns The icon emoji string, or null if this category has none.
     */
    public String icon() { return icon; }                               // expose icon field read-only
}
