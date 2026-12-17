package app.warmdrive;

/** Example needs for local runs and the demo. */
final class Seed {

    private Seed() {
    }

    static void load(DriveService service, String code) {
        service.createNeed(code, "Rain Basera night shelter", "Jaipur", "Blankets", 50);
        service.createNeed(code, "Girls' hostel, Sector 9", "Chandigarh", "Woollen jackets", 30);
        service.createNeed(code, "Railway station outreach", "Lucknow", "Thermal socks (pairs)", 120);
        service.createNeed(code, "Old-age home", "Delhi", "Room heaters", 4);
    }
}
