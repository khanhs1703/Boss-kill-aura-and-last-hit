package com.example.addon.modules;

import com.example.bosshunter.mixin.BossBarHudAccessor;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Categories;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.gui.hud.ClientBossBar;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.boss.dragon.EnderDragonEntity;
import net.minecraft.entity.boss.dragon.EnderDragonPart;
import net.minecraft.util.Hand;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class BossKillAura extends Module {
    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Double> range = sg.add(new DoubleSetting.Builder()
        .name("attack-range").description("Tầm đánh.").defaultValue(4.5).min(1).sliderMax(6).build());
    private final Setting<Double> scanRange = sg.add(new DoubleSetting.Builder()
        .name("scan-range").description("Tầm quét tìm entity khớp tên boss bar.").defaultValue(64).min(8).sliderMax(128).build());
    private final Setting<Boolean> rotate = sg.add(new BoolSetting.Builder()
        .name("rotate").description("Quay đầu về phía boss khi đánh.").defaultValue(true).build());
    private final Setting<Boolean> strictWeakest = sg.add(new BoolSetting.Builder()
        .name("strict-weakest").description("Nếu boss yếu nhất ngoài tầm thì đứng im, không đánh con còn lại.").defaultValue(true).build());
    private final Setting<Boolean> smartCooldown = sg.add(new BoolSetting.Builder()
        .name("smart-last-hit").description("Khi boss sắp chết, đánh ngay khi sát thương (theo cooldown) đủ giết, không chờ đầy cooldown.").defaultValue(true).build());
    private final Setting<Double> fullCooldown = sg.add(new DoubleSetting.Builder()
        .name("cooldown").description("Mức cooldown tối thiểu cho đòn đánh thường.").defaultValue(0.95).min(0).max(1).build());
    private final Setting<Double> damageOverride = sg.add(new DoubleSetting.Builder()
        .name("damage-override").description("Sát thương 1 đòn đầy cooldown (0 = tự học theo máu boss giảm). Dùng khi server có damage riêng như DMG trên màn hình.")
        .defaultValue(0).min(0).sliderMax(2000).build());
    private final Setting<Double> safety = sg.add(new DoubleSetting.Builder()
        .name("lethal-margin").description("Hệ số an toàn: coi là giết được nếu dmg*hệ số >= máu còn lại.").defaultValue(1.0).min(0.5).max(1.5).build());
    private final Setting<Boolean> includePlayers = sg.add(new BoolSetting.Builder()
        .name("npc-players").description("Cho phép boss là NPC dạng người chơi.").defaultValue(true).build());

    private static final Pattern HP = Pattern.compile("([\\d.,]+)\\s*([kKmMbB]?)\\s*/\\s*([\\d.,]+)\\s*([kKmMbB]?)");

    private double learnedDamage = 0;       // sát thương/1 đòn đầy cooldown (EMA)
    private Entity lastTarget;
    private double hpBeforeHit = -1;
    private double factorAtHit = 1;
    private int hitTick = -100;
    private int tickCount = 0;

    public BossKillAura() {
        super(Categories.Combat, "boss-kill-aura", "Quét boss bar và chỉ killaura boss, ưu tiên boss yếu máu nhất.");
    }

    @Override
    public void onActivate() {
        learnedDamage = 0; lastTarget = null; hpBeforeHit = -1;
    }

    // ---------------------------------------------------------------- main loop
    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;
        tickCount++;
        learnFromLastHit();

        List<Boss> bosses = scanBosses();
        if (bosses.isEmpty()) return;

        double dmg = estimatedDamage();

        // Chọn mục tiêu: boss giết được ngay (hp <= dmg) ưu tiên, sau đó boss yếu máu nhất.
        bosses.sort(Comparator.comparingDouble((Boss b) -> b.hp));
        Boss weakest = bosses.get(0);
        Boss pick = null;

        if (dmg > 0) {
            for (Boss b : bosses) {
                if (b.hp <= dmg * safety.get() && inRange(b)) { pick = b; break; }
            }
        }
        if (pick == null) {
            if (inRange(weakest)) pick = weakest;
            else if (!strictWeakest.get()) {
                for (Boss b : bosses) if (inRange(b)) { pick = b; break; }
            }
        }
        if (pick == null) return;

        double cd = mc.player.getAttackCooldownProgress(0.5f);
        if (cd < requiredCooldown(pick, dmg)) return;

        final Boss target = pick;
        if (rotate.get()) {
            Rotations.rotate(Rotations.getYaw(target.hitEntity), Rotations.getPitch(target.hitEntity), 50, () -> hit(target, cd));
        } else {
            hit(target, cd);
        }
    }

    private double requiredCooldown(Boss b, double dmg) {
        double normal = fullCooldown.get();
        if (!smartCooldown.get() || dmg <= 0) return normal;
        // vanilla: damage nhân (0.2 + 0.8 * cd^2). Tìm cd nhỏ nhất đủ giết.
        double need = b.hp / (dmg * safety.get());
        if (need > 1.0) return normal;               // chưa giết được -> đánh đầy cooldown
        if (need <= 0.2) return 0;
        return Math.min(normal, Math.sqrt((need - 0.2) / 0.8));
    }

    private void hit(Boss b, double cd) {
        mc.interactionManager.attackEntity(mc.player, b.hitEntity);
        mc.player.swingHand(Hand.MAIN_HAND);
        lastTarget = b.hitEntity;
        hpBeforeHit = b.hp;
        factorAtHit = 0.2 + 0.8 * cd * cd;
        hitTick = tickCount;
    }

    // ---------------------------------------------------------------- damage
    private double estimatedDamage() {
        if (damageOverride.get() > 0) return damageOverride.get();
        if (learnedDamage > 0) return learnedDamage;
        return mc.player.getAttributeValue(EntityAttributes.ATTACK_DAMAGE); // chỉ là ước lượng vanilla
    }

    /** Tự học sát thương thật: so máu boss trước/sau đòn đánh. */
    private void learnFromLastHit() {
        if (lastTarget == null || hpBeforeHit < 0) return;
        int dt = tickCount - hitTick;
        if (dt < 2) return;
        if (dt > 12 || !lastTarget.isAlive()) { lastTarget = null; hpBeforeHit = -1; return; }
        Double now = readHp(lastTarget, null);
        if (now != null && now < hpBeforeHit) {
            double sample = (hpBeforeHit - now) / factorAtHit;
            learnedDamage = learnedDamage <= 0 ? sample : learnedDamage * 0.5 + sample * 0.5;
            lastTarget = null; hpBeforeHit = -1;
        }
    }

    // ---------------------------------------------------------------- boss scan
    private static class Boss {
        Entity entity;       // entity chính
        Entity hitEntity;    // entity thực sự để đánh (rồng: part)
        double hp;
        double barPercent;
    }

    private boolean inRange(Boss b) {
        return mc.player.distanceTo(b.hitEntity) <= range.get();
    }

    private List<Boss> scanBosses() {
        Map<UUID, ClientBossBar> bars =
            ((BossBarHudAccessor) mc.inGameHud.getBossBarHud()).bosshunter$getBossBars();
        if (bars.isEmpty()) return List.of();

        List<Boss> result = new ArrayList<>();
        Set<Integer> used = new HashSet<>();

        for (ClientBossBar bar : bars.values()) {
            String title = bar.getName().getString();
            String core = normalize(title);
            if (core.length() < 3) continue;
            Double barHp = parseCurrentHp(title);

            for (Entity e : mc.world.getEntities()) {
                if (!(e instanceof LivingEntity) || e == mc.player || !e.isAlive()) continue;
                if (e instanceof net.minecraft.entity.player.PlayerEntity && !includePlayers.get()) continue;
                if (mc.player.distanceTo(e) > scanRange.get()) continue;
                if (used.contains(e.getId())) continue;

                String en = normalize(e.getName().getString());
                if (e.hasCustomName()) en = normalize(e.getCustomName().getString());
                if (en.length() < 3) continue;
                if (!(en.contains(core) || core.contains(en))) continue;

                Boss b = new Boss();
                b.entity = e;
                b.hitEntity = e;
                if (e instanceof EnderDragonEntity d) {
                    EnderDragonPart nearest = null; double best = Double.MAX_VALUE;
                    for (EnderDragonPart p : d.getBodyParts()) {
                        double dist = mc.player.squaredDistanceTo(p);
                        if (dist < best) { best = dist; nearest = p; }
                    }
                    if (nearest != null) b.hitEntity = nearest;
                }
                b.barPercent = bar.getPercent();
                Double hp = readHp(e, barHp);
                b.hp = hp != null ? hp : b.barPercent * 1_000_000; // fallback: so sánh theo %
                result.add(b);
                used.add(e.getId());
                break; // 1 bar -> 1 entity gần khớp đầu tiên
            }
        }
        return result;
    }

    /** Máu còn lại: ưu tiên số "cur/max" trên tên entity, sau đó bar title, cuối cùng health thật. */
    private Double readHp(Entity e, Double barHp) {
        Double fromName = parseCurrentHp(e.getName().getString());
        if (fromName == null && e.hasCustomName()) fromName = parseCurrentHp(e.getCustomName().getString());
        if (fromName != null) return fromName;
        if (barHp != null) return barHp;
        if (e instanceof LivingEntity le && le.getMaxHealth() > 0) return (double) (le.getHealth() + le.getAbsorptionAmount());
        return null;
    }

    private static Double parseCurrentHp(String text) {
        Matcher m = HP.matcher(strip(text));
        if (!m.find()) return null;
        return toNumber(m.group(1), m.group(2));
    }

    private static double toNumber(String num, String suffix) {
        double v;
        try { v = Double.parseDouble(num.replace(",", "")); } catch (Exception ex) { return 0; }
        return switch (suffix.toLowerCase()) {
            case "k" -> v * 1_000;
            case "m" -> v * 1_000_000;
            case "b" -> v * 1_000_000_000;
            default -> v;
        };
    }

    private static String strip(String s) {
        return s.replaceAll("§.", "");
    }

    /** Chuẩn hóa tên: bỏ mã màu, phần trong ()/[], số máu, ký hiệu; chữ thường. */
    private static String normalize(String s) {
        s = strip(s);
        s = s.replaceAll("\\([^)]*\\)", " ").replaceAll("\\[[^]]*]", " ");
        s = HP.matcher(s).replaceAll(" ");
        s = s.replaceAll("[^\\p{L}\\p{N}]", "");
        return s.toLowerCase();
    }

    @Override
    public String getInfoString() {
        return learnedDamage > 0 ? String.format("dmg~%.1f", learnedDamage) : null;
    }
}
