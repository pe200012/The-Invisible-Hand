package com.fs.starfarer.api.util;

import com.fs.starfarer.api.characters.PersonAPI;

public class Misc {
    public static native boolean isExtended();

    public static native float getOfficerSalary(PersonAPI person);

    public static native float getOfficerSalary(PersonAPI person, boolean includeMerc, boolean includeBase, boolean includeSkills);
}
