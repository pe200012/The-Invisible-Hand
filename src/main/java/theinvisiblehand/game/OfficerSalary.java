package theinvisiblehand.game;

import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.util.Misc;

final class OfficerSalary {
    private static boolean legacy;

    // 0.98.5a replaced the 1-arg overload with the 4-arg form; Nex 0.12.3d calls it with (person, false, false, false).
    static float of(PersonAPI person) {
        if (!legacy) {
            try {
                return Misc.getOfficerSalary(person, false, false, false);
            } catch (NoSuchMethodError e) {
                legacy = true;
            }
        }
        return Misc.getOfficerSalary(person);
    }
}
