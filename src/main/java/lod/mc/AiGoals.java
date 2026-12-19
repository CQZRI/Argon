/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.minecraft.world.entity.Mob
 *  net.minecraft.world.entity.ai.goal.GoalSelector
 */
package lod.mc;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.GoalSelector;

public final class AiGoals {
    private static final Set<String> ALL = Set.of("wateravoidingrandomstrollgoal", "randomstrollgoal", "lookatplayergoal", "randomlookaroundgoal", "floatgoal", "panicgoal", "breedgoal", "temptgoal", "followparentgoal", "randomswimminggoal", "followflockleadergoal", "eatblockgoal", "avoidentitygoal");
    private static Set<String> wanted;
    private static boolean announced;

    private AiGoals() {
    }

    private static Set<String> wanted() {
        if (wanted != null) {
            return wanted;
        }
        String string = System.getProperty("lod.ai.strip", "");
        HashSet<String> hashSet = new HashSet<String>();
        for (String string2 : string.split(",")) {
            String string3 = string2.trim().toLowerCase(Locale.ROOT);
            if (string3.isEmpty()) continue;
            hashSet.add(string3);
        }
        if (hashSet.contains("all")) {
            hashSet.remove("all");
            hashSet.addAll(ALL);
        }
        wanted = hashSet;
        System.out.println("[lod] ai strip: " + String.valueOf(hashSet.isEmpty() ? "<off>" : hashSet));
        return wanted;
    }

    public static void apply(Mob mob) {
        Set<String> set = AiGoals.wanted();
        if (set.isEmpty()) {
            return;
        }
        GoalSelector goalSelector = mob.getGoalSelector();
        int n = goalSelector.getAvailableGoals().size();
        goalSelector.removeAllGoals(goal -> set.contains(goal.getClass().getSimpleName().toLowerCase(Locale.ROOT)));
        int n2 = n - goalSelector.getAvailableGoals().size();
        if (n2 > 0 && !announced) {
            announced = true;
            System.out.printf("[lod] ai strip: %s lost %d/%d goals%n", mob.getType().toShortString(), n2, n);
        }
    }

    public static Set<String> names() {
        return AiGoals.wanted();
    }
}

