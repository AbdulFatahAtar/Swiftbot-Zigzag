import swiftbot.*;

import java.awt.image.BufferedImage;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class Zigzag {

    // ----- SwiftBot -----
    static SwiftBotAPI swiftBot;

    // ----- CLI -----
    static final Scanner reader = new Scanner(System.in);

    // ----- Buttons flags -----
    static volatile boolean paused = false; // A pause, B resume
    static volatile boolean repeatRequested = false; // Y
    static volatile boolean exitRequested = false; // X

    // ----- Log file -----
    static final String LOG_FILE = "zigzag_log.txt";

    // ----- Journey statistics across runs -----
    static final JourneyStatistics stats = new JourneyStatistics();

    public static void main(String[] args) throws InterruptedException {

        // 1) Initialise SwiftBot (same style as lecturer file)
        try {
            swiftBot = SwiftBotAPI.INSTANCE;
        } catch (Exception e) {
            System.out.println("\nI2C disabled!");
            System.exit(5);
        }

        printWelcomeArt();
        setupPauseResumeButtons(); // A/B always available

        // Main control flow loop (planning: repeat journeys)
        while (true) {

            // --- QR scan + validate (subprocess) ---
            String qrText = scanValidQRLoop();
            if (qrText == null) {
                // user chose exit from the rescan screen
                break;
            }

            QRInputValidator validator = new QRInputValidator();
            validator.validate(qrText);
            int totalLengthCm = validator.getValue1();
            int sections = validator.getValue2();

            int sectionLengthCm = totalLengthCm / sections;

            // --- Display calculations (planning: show computed values) ---
            int totalForwardCm = ZigzagMath.totalForwardDistanceCm(sectionLengthCm, sections);
            double straightLineCm = ZigzagMath.straightLineDistanceCm(sectionLengthCm, sections);

            System.out.println("\n--- Parsed QR Values ---");
            System.out.println("QR: " + qrText);
            System.out.println("Value1 total length (cm): " + totalLengthCm);
            System.out.println("Value2 sections: " + sections);
            System.out.println("Section length (cm): " + sectionLengthCm);

            System.out.println("\n--- Movement Calculations ---");
            System.out.println("Total forward distance (cm): " + totalForwardCm);
            System.out.println("Straight-line distance (cm): " + String.format("%.2f", straightLineCm));

            // --- R21: Orientation choice after valid QR (left-first / right-first) ---
            boolean firstTurnLeft = chooseOrientation();

            // --- Random speed (per journey) + time from calibration model ---
            int wheelSpeed = SpeedAndTimeCalculator.randomWheelSpeed();
            long sectionTimeMs = SpeedAndTimeCalculator.sectionTimeMillis(sectionLengthCm, wheelSpeed);

            System.out.println("\n--- Speed + Timing ---");
            System.out.println("Random wheel speed: " + wheelSpeed);
            System.out.println("Section time (ms): " + sectionTimeMs);

            // Confirm run
            if (!confirmStart()) {
                System.out.println("\nCancelled.");
                // Go to Y/X prompt (planning: after a journey step, user can repeat/exit)
                if (!promptRepeatOrExit())
                    break;
                else
                    continue;
            }

            // --- Forward traversal (with pause/resume) ---
            System.out.println("\n--- Forward Zigzag Starting ---");
            System.out.println("Buttons: A = Pause, B = Resume");

            paused = false;
            long forwardStart = System.currentTimeMillis();

            ArrayList<String> turnLog = ForwardZigzagTraversal.runForward(
                    swiftBot, sections, wheelSpeed, sectionTimeMs, firstTurnLeft);

            long forwardEnd = System.currentTimeMillis();
            long forwardDurationMs = forwardEnd - forwardStart;

            System.out.println("\n--- Forward Complete ---");
            System.out.println("Turns: " + turnLog);

            // --- Retrace (mirror back to start) ---
            System.out.println("\n--- Retrace Starting ---");
            RetraceZigzagPath.runRetrace(swiftBot, sections, wheelSpeed, sectionTimeMs, turnLog);
            System.out.println("\n--- Retrace Complete ---");

            safeStopAndLightsOff();

            // --- Logging + statistics subprocess ---
            JourneyRecord record = new JourneyRecord(
                    qrText, totalLengthCm, sections, sectionLengthCm,
                    totalForwardCm, straightLineCm, wheelSpeed, sectionTimeMs,
                    forwardDurationMs, turnLog);

            writeRunLogToFile(record);
            stats.update(record);

            // --- R19: prompt Y repeat or X exit ---
            if (!promptRepeatOrExit())
                break;
        }

        // --- R20: final summary before termination ---
        printFinalSummary();

        disableAllButtons();
        safeStopAndLightsOff();
        reader.close();
        System.out.println("\nProgram finished.");
    }

    // ==========================================================
    // UI
    // ==========================================================

    private static void printWelcomeArt() {
        System.out.println(
                ">>=========================================================================================================<<\n"
                        + "||                                          /                            /                                 ||\n"
                        + "||                                         /  .----------.              /                                  ||\n"
                        + "||                                        /  /            \\            /                                   ||\n"
                        + "||                                       / _(.-. _...._ .-.)_         /                                    ||\n"
                        + "||                                      / (_)`-' __()__ `-'(_)       /                                     ||\n"
                        + "||                                     / (....__|======|__....)     /                                      ||\n"
                        + "||                                    /   | |    ~~~~~~    | |     /                                       ||\n"
                        + "||                                   /    `-'              `-'    /                                        ||\n"
                        + "||                                  /                            /                                         ||\n"
                        + "||                                 /                            /                                          ||\n"
                        + "||                                 \\                            \\                                          ||\n"
                        + "||                                  \\                            \\                                         ||\n"
                        + "||                                   \\                            \\                                        ||\n"
                        + "||     __        __     _             \\                  _         \\ _____ _                               ||\n"
                        + "||     \\ \\      / /___ | |  ___  ___   _ __ ___    ___  | |_  ___   |__  /(_)  __ _  ____ __ _   __ _      ||\n"
                        + "||      \\ \\ /\\ / // _ \\| | / __|/ _ \\ | '_ ` _ \\  / _ \\ | __|/ _ \\    / / | | / _` ||_  // _` | / _` |     ||\n"
                        + "||       \\ V  V /|  __/| || (__| (_) || | | | | ||  __/ | |_| (_) |  / /_ | || (_| | / /| (_| || (_| |     ||\n"
                        + "||        \\_/\\_/  \\___||_| \\___|\\___/ |_| |_| |_| \\___|  \\__|\\___/  /____||_| \\__, |/___|\\__,_| \\__, |     ||\n"
                        + "||                                          \\                            \\    |___/             |___/      ||\n"
                        + "||                                           \\                            \\                                ||\n"
                        + "||                                            \\                            \\                               ||\n"
                        + "||                                            /                            /                               ||\n"
                        + "||                                           /                            /                                ||\n"
                        + "||                                          /                            /                                 ||\n"
                        + "||                                         /                            /                                  ||\n"
                        + "||                                        /                            /                                   ||\n"
                        + "||                                       /                            /                                    ||\n"
                        + "||                                      /                            /                                     ||\n"
                        + "||                                     /                            /                                      ||\n"
                        + "||                                    /                            /                                       ||\n"
                        + "||                                   /                            /                                        ||\n"
                        + ">>=========================================================================================================<<\n");

        System.out.println("SwiftBot Zigzag (Task 2) - CLI");
    }

    private static boolean confirmStart() {
        System.out.print("\nConfirm execution? (y/n): ");
        String ans = reader.nextLine().trim().toLowerCase();
        return ans.equals("y") || ans.equals("yes");
    }

    // ==========================================================
    // QR Scan + Validation subprocess (rescan if invalid)
    // ==========================================================

    private static String scanValidQRLoop() throws InterruptedException {

        while (true) {

            if (!runQuickHardwareCheck()) {
                System.out.println("\nERROR: Hardware check failed.");
                System.out.println("Press Y to try again, or X to exit.");
                if (!promptRepeatOrExit())
                    return null; // exit
                else
                    continue;
            }

            System.out.println("\nPress Enter to scan a QR code.");
            System.out.println("Expected QR format: Value1-Value2 (example: 20-6)");
            System.out.print("> ");
            reader.nextLine();

            String qrText = scanQRCodeWithRetries(10);

            if (qrText == null || qrText.isEmpty()) {
                System.out.println("\nERROR: No QR code detected.");
                System.out.println("Press Y to rescan, or X to exit.");
                if (!promptRepeatOrExit())
                    return null; // exit
                else
                    continue;
            }

            QRInputValidator validator = new QRInputValidator();
            boolean valid = validator.validate(qrText);

            if (!valid) {
                System.out.println("\nERROR: Invalid QR code data.");
                System.out.println("Press Y to rescan, or X to exit.");
                if (!promptRepeatOrExit())
                    return null;
                else
                    continue;
            }

            return qrText.trim();
        }
    }

    private static String scanQRCodeWithRetries(int maxAttempts) {
        int attempts = 0;

        while (attempts <= maxAttempts) {
            System.out.println("Scanning for QR code...");

            try {
                BufferedImage img = swiftBot.getQRImage();
                String decoded = swiftBot.decodeQRImage(img);

                if (decoded != null && !decoded.isEmpty()) {
                    System.out.println("SUCCESS: QR code found");
                    System.out.println("Decoded message: " + decoded);
                    return decoded.trim();
                }

                attempts++;

            } catch (Exception e) {
                System.out.println("Unable to find QR code...trying again...");
                attempts++;
            }
        }
        return "";
    }

    // ==========================================================
    // R21 Orientation selection
    // ==========================================================

    private static boolean chooseOrientation() {
        while (true) {
            System.out.println("\nSelect initial zigzag orientation:");
            System.out.println("[1] Left-first");
            System.out.println("[2] Right-first");
            System.out.print("Enter selection (1-2): ");

            String ans = reader.nextLine().trim();

            if (ans.equals("1"))
                return true;
            if (ans.equals("2"))
                return false;

            System.out.println("ERROR: Please enter 1 or 2.");
        }
    }

    // ==========================================================
    // R19 Y repeat / X exit (Buttons only)
    // ==========================================================

    private static boolean promptRepeatOrExit() throws InterruptedException {
        repeatRequested = false;
        exitRequested = false;

        setupYandXButtons();

        System.out.println("\nPress Button Y to run again, or Button X to exit.");

        while (!repeatRequested && !exitRequested) {
            Thread.sleep(50);
        }

        // disable so they don't keep firing
        try {
            swiftBot.disableButton(Button.Y);
        } catch (Exception ignored) {
        }
        try {
            swiftBot.disableButton(Button.X);
        } catch (Exception ignored) {
        }

        return repeatRequested && !exitRequested;
    }

    // ==========================================================
    // Hardware helpers + buttons
    // ==========================================================

    private static boolean runQuickHardwareCheck() {
        try {
            swiftBot.fillUnderlights(new int[] { 0, 20, 0 });
            Thread.sleep(150);
            swiftBot.disableUnderlights();

            BufferedImage img = swiftBot.getQRImage();
            return img != null;

        } catch (Exception e) {
            return false;
        }
    }

    private static void safeStopAndLightsOff() {
        try {
            swiftBot.move(0, 0, 1);
        } catch (Exception ignored) {
        }
        try {
            swiftBot.disableUnderlights();
        } catch (Exception ignored) {
        }
    }

    private static void setupPauseResumeButtons() {
        try {
            swiftBot.enableButton(Button.A, () -> paused = true);
            swiftBot.enableButton(Button.B, () -> paused = false);
        } catch (Exception e) {
            System.out.println("ERROR occurred when setting up Pause/Resume buttons.");
            e.printStackTrace();
            System.exit(5);
        }
    }

    private static void setupYandXButtons() {
        try {
            swiftBot.enableButton(Button.Y, () -> repeatRequested = true);
            swiftBot.enableButton(Button.X, () -> exitRequested = true);
        } catch (Exception e) {
            System.out.println("ERROR occurred when setting up Y/X buttons.");
            e.printStackTrace();
            System.exit(5);
        }
    }

    private static void disableAllButtons() {
        try {
            swiftBot.disableAllButtons();
        } catch (Exception ignored) {
        }
    }

    // ==========================================================
    // Logging + Statistics
    // ==========================================================

    private static void writeRunLogToFile(JourneyRecord record) {

        String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

        try (PrintWriter out = new PrintWriter(new FileWriter(LOG_FILE, true))) {
            out.println("============================================================");
            out.println("Run time: " + time);
            out.println("QR input: " + record.qrText);
            out.println("Value1 total length (cm): " + record.totalLengthCm);
            out.println("Value2 sections: " + record.sections);
            out.println("Section length (cm): " + record.sectionLengthCm);

            out.println("Wheel speed: " + record.wheelSpeed);
            out.println("Section time (ms): " + record.sectionTimeMs);

            out.println("Total forward path length (cm): " + record.totalForwardCm);
            out.println("Forward duration (ms): " + record.forwardDurationMs);
            out.println("Straight-line distance (cm): " + String.format("%.2f", record.straightLineCm));

            out.println("Turn log: " + record.turnLog);
            out.println("============================================================");
            out.println();

            System.out.println("\nLog saved to: " + LOG_FILE);

        } catch (Exception e) {
            System.out.println("WARNING: Could not write log file.");
        }
    }

    private static void printFinalSummary() {
        System.out.println("\n--- Program Summary and Termination ---");
        System.out.println("Total journeys completed: " + stats.journeysCompleted);

        if (stats.journeysCompleted > 0) {
            System.out.println("\nLongest straight-line journey:");
            System.out.println("  QR: " + stats.longest.qrText);
            System.out.println("  Straight-line (cm): " + String.format("%.2f", stats.longest.straightLineCm));

            System.out.println("\nShortest straight-line journey:");
            System.out.println("  QR: " + stats.shortest.qrText);
            System.out.println("  Straight-line (cm): " + String.format("%.2f", stats.shortest.straightLineCm));
        }

        System.out.println("\nLog file path: " + LOG_FILE);
        System.out.println("\nShutting down: motors stopped, LEDs off.");
    }
}

// ==========================================================
// Data classes
// ==========================================================

class JourneyRecord {
    final String qrText;

    final int totalLengthCm;
    final int sections;
    final int sectionLengthCm;

    final int totalForwardCm;
    final double straightLineCm;

    final int wheelSpeed;
    final long sectionTimeMs;

    final long forwardDurationMs;
    final ArrayList<String> turnLog;

    JourneyRecord(String qrText,
            int totalLengthCm,
            int sections,
            int sectionLengthCm,
            int totalForwardCm,
            double straightLineCm,
            int wheelSpeed,
            long sectionTimeMs,
            long forwardDurationMs,
            ArrayList<String> turnLog) {

        this.qrText = qrText;
        this.totalLengthCm = totalLengthCm;
        this.sections = sections;
        this.sectionLengthCm = sectionLengthCm;
        this.totalForwardCm = totalForwardCm;
        this.straightLineCm = straightLineCm;
        this.wheelSpeed = wheelSpeed;
        this.sectionTimeMs = sectionTimeMs;
        this.forwardDurationMs = forwardDurationMs;
        this.turnLog = turnLog;
    }
}

class JourneyStatistics {
    int journeysCompleted = 0;
    JourneyRecord longest = null;
    JourneyRecord shortest = null;

    void update(JourneyRecord record) {
        journeysCompleted++;

        if (longest == null || record.straightLineCm > longest.straightLineCm) {
            longest = record;
        }
        if (shortest == null || record.straightLineCm < shortest.straightLineCm) {
            shortest = record;
        }
    }
}

// ==========================================================
// Validation
// ==========================================================

class QRInputValidator {

    private int value1; // total length (cm)
    private int value2; // sections
    private boolean isValid;

    public QRInputValidator() {
        isValid = false;
    }

    public boolean validate(String qrText) {

        if (qrText == null || qrText.trim().isEmpty()) {
            System.out.println("Error: QR code is empty.");
            return false;
        }

        qrText = qrText.trim();

        // exactly one hyphen
        if (!qrText.contains("-") || qrText.indexOf("-") != qrText.lastIndexOf("-")) {
            System.out.println("Error: QR code must contain exactly one hyphen in format Value1-Value2.");
            return false;
        }

        String[] parts = qrText.split("-");
        if (parts.length != 2) {
            System.out.println("Error: QR code must contain two values separated by a hyphen.");
            return false;
        }

        String part1 = parts[0];
        String part2 = parts[1];

        if (!part1.matches("\\d+")) {
            System.out.println("Error: Value1 must contain digits only.");
            return false;
        }
        if (!part2.matches("\\d+")) {
            System.out.println("Error: Value2 must contain digits only.");
            return false;
        }

        value1 = Integer.parseInt(part1);
        value2 = Integer.parseInt(part2);

        // Value1 range 15..85 (cm)
        if (value1 < 15 || value1 > 85) {
            System.out.println("Error: Value1 must be between 15 and 85 centimetres.");
            return false;
        }

        // Value2 even and <= 12
        if (value2 <= 0) {
            System.out.println("Error: Value2 must be greater than 0.");
            return false;
        }
        if (value2 % 2 != 0) {
            System.out.println("Error: Value2 must be an even number.");
            return false;
        }
        if (value2 > 12) {
            System.out.println("Error: Value2 must not exceed 12.");
            return false;
        }

        isValid = true;
        return true;
    }

    public int getValue1() {
        return value1;
    }

    public int getValue2() {
        return value2;
    }

    public boolean isValid() {
        return isValid;
    }
}

// ==========================================================
// Maths
// ==========================================================

class ZigzagMath {

    public static int totalForwardDistanceCm(int sectionLengthCm, int sections) {
        return sectionLengthCm * sections;
    }

    public static double straightLineDistanceCm(int sectionLengthCm, int sections) {
        int half = sections / 2;
        int dx = half * sectionLengthCm;
        int dy = half * sectionLengthCm;
        return Math.sqrt((dx * dx) + (dy * dy));
    }
}

// ==========================================================
// Speed + Time (Calibration model placeholder)
// ==========================================================

class SpeedAndTimeCalculator {

    private static final Random RAND = new Random();

    // TODO: Replace with calibration results
    private static final int MIN_SPEED = 40;
    private static final int MAX_SPEED = 80;

    // TODO: Replace with calibration table/measurements
    private static final int CALIBRATION_SPEED = 60;
    private static final double CM_PER_SECOND_AT_CALIBRATION_SPEED = 20.0;

    public static int randomWheelSpeed() {
        return RAND.nextInt((MAX_SPEED - MIN_SPEED) + 1) + MIN_SPEED;
    }

    public static long sectionTimeMillis(int sectionLengthCm, int wheelSpeed) {
        double cmPerSecond = CM_PER_SECOND_AT_CALIBRATION_SPEED * ((double) wheelSpeed / CALIBRATION_SPEED);
        if (cmPerSecond <= 0.1)
            cmPerSecond = 0.1;

        double seconds = sectionLengthCm / cmPerSecond;
        return (long) Math.round(seconds * 1000.0);
    }
}

// ==========================================================
// Forward Traversal (alternating LEDs, stop 1s, pause/resume)
// ==========================================================

class ForwardZigzagTraversal {

    private static final int[] GREEN_LED = { 0, 255, 0 };
    private static final int[] BLUE_LED = { 0, 0, 255 };

    private static final int WAIT_BETWEEN_SECTIONS_MS = 1000;
    private static final int MOVE_CHUNK_MS = 200;

    // TODO: Replace with calibration
    private static final int TURN_90_MS = 650;

    public static ArrayList<String> runForward(SwiftBotAPI bot,
            int sections,
            int wheelSpeed,
            long sectionTimeMs,
            boolean firstTurnLeft) {

        ArrayList<String> turnLog = new ArrayList<>();
        boolean turnLeft = firstTurnLeft;

        try {
            for (int section = 1; section <= sections; section++) {

                // LED alternation
                if (section % 2 == 1)
                    bot.fillUnderlights(GREEN_LED);
                else
                    bot.fillUnderlights(BLUE_LED);

                // move forward one section with pause support
                moveForwardWithPause(bot, wheelSpeed, sectionTimeMs);

                // stop and wait 1 second
                bot.move(0, 0, 1);
                Thread.sleep(WAIT_BETWEEN_SECTIONS_MS);

                // no turn after last section
                if (section == sections)
                    break;

                // turn
                if (turnLeft) {
                    turnLeft90(bot, wheelSpeed);
                    turnLog.add("L");
                } else {
                    turnRight90(bot, wheelSpeed);
                    turnLog.add("R");
                }
                turnLeft = !turnLeft;
            }
        } catch (InterruptedException e) {
            System.out.println("Forward interrupted: " + e.getMessage());
        } finally {
            try {
                bot.move(0, 0, 1);
            } catch (Exception ignored) {
            }
        }

        return turnLog;
    }

    private static void moveForwardWithPause(SwiftBotAPI bot, int wheelSpeed, long totalMs)
            throws InterruptedException {
        long remaining = totalMs;

        while (remaining > 0) {

            while (Zigzag.paused) {
                bot.move(0, 0, 1);
                Thread.sleep(200);
            }

            int chunk = (int) Math.min(MOVE_CHUNK_MS, remaining);
            bot.move(wheelSpeed, wheelSpeed, chunk);
            remaining -= chunk;
        }
    }

    private static void turnLeft90(SwiftBotAPI bot, int wheelSpeed) {
        bot.move(-wheelSpeed, wheelSpeed, TURN_90_MS);
        bot.move(0, 0, 1);
    }

    private static void turnRight90(SwiftBotAPI bot, int wheelSpeed) {
        bot.move(wheelSpeed, -wheelSpeed, TURN_90_MS);
        bot.move(0, 0, 1);
    }
}

// ==========================================================
// Retrace (same LEDs, stop 1s, opposite turns)
// ==========================================================

class RetraceZigzagPath {

    private static final int[] GREEN_LED = { 0, 255, 0 };
    private static final int[] BLUE_LED = { 0, 0, 255 };

    private static final int WAIT_BETWEEN_SECTIONS_MS = 1000;

    // TODO: Replace with calibration
    private static final int TURN_90_MS = 650;
    private static final int TURN_180_MS = 1300;

    public static void runRetrace(SwiftBotAPI bot,
            int sections,
            int wheelSpeed,
            long sectionTimeMs,
            ArrayList<String> forwardTurns) {

        try {
            // turn around 180 to face back
            turnAround180(bot, wheelSpeed);

            for (int section = sections; section >= 1; section--) {

                // same LED rule as forward
                if (section % 2 == 1)
                    bot.fillUnderlights(GREEN_LED);
                else
                    bot.fillUnderlights(BLUE_LED);

                // move forward one section towards start
                bot.move(wheelSpeed, wheelSpeed, (int) sectionTimeMs);

                bot.move(0, 0, 1);
                Thread.sleep(WAIT_BETWEEN_SECTIONS_MS);

                if (section == 1)
                    break;

                // apply opposite turn of forward at that corner
                int cornerIndex = section - 2; // 0-based
                if (cornerIndex >= 0 && cornerIndex < forwardTurns.size()) {

                    String forwardTurn = forwardTurns.get(cornerIndex);

                    if ("L".equals(forwardTurn)) {
                        turnRight90(bot, wheelSpeed);
                    } else {
                        turnLeft90(bot, wheelSpeed);
                    }
                }
            }

        } catch (InterruptedException e) {
            System.out.println("Retrace interrupted: " + e.getMessage());
        } finally {
            try {
                bot.move(0, 0, 1);
            } catch (Exception ignored) {
            }
            try {
                bot.disableUnderlights();
            } catch (Exception ignored) {
            }
        }
    }

    private static void turnLeft90(SwiftBotAPI bot, int wheelSpeed) {
        bot.move(-wheelSpeed, wheelSpeed, TURN_90_MS);
        bot.move(0, 0, 1);
    }

    private static void turnRight90(SwiftBotAPI bot, int wheelSpeed) {
        bot.move(wheelSpeed, -wheelSpeed, TURN_90_MS);
        bot.move(0, 0, 1);
    }

    private static void turnAround180(SwiftBotAPI bot, int wheelSpeed) {
        bot.move(wheelSpeed, -wheelSpeed, TURN_180_MS);
        bot.move(0, 0, 1);
    }
}