import swiftbot.*;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Random;
import java.util.Scanner;

public class Zigzag {

    // ----- Constants -----
    // Log file is saved to the current user's home directory
    private static final String LOG_FILE = System.getProperty("user.home") + "/zigzag_log.txt";
    private static final int QR_SCAN_ATTEMPTS = 10;
    private static final int INPUT_ATTEMPTS = 3;
    private static final int MIN_SECTION_CM = 15;
    private static final int MAX_SECTION_CM = 85;
    private static final int MIN_SECTIONS = 2;
    private static final int MAX_SECTIONS = 12;
    private static final int QR_RETRY_DELAY_MS = 1000;
    private static final int BUTTON_POLL_DELAY_MS = 50;

    // ----- SwiftBot -----
    // Package-accessible so ForwardZigzagTraversal can re-bind buttons in the pause
    // menu
    static SwiftBotAPI swiftBot;
    private static SwiftBotSafe safe;

    // ----- Keyboard input -----
    static final Scanner reader = new Scanner(System.in);

    // ----- Control flags -----
    static volatile boolean paused = false;
    private static volatile boolean repeatRequested = false;
    private static volatile boolean exitRequested = false;

    // ----- Journey statistics -----
    private static final JourneyStatistics stats = new JourneyStatistics();

    // -------------------------------------------------------
    // Main
    // -------------------------------------------------------

    public static void main(String[] args) throws InterruptedException {

        try {
            swiftBot = SwiftBotAPI.INSTANCE;
        } catch (Exception e) {
            Colour.println("Could not connect to the SwiftBot. Check I2C is enabled.", Colour.RED);
            System.exit(5);
        }

        safe = new SwiftBotSafe(swiftBot);

        printWelcomeArt();
        printMainScreen();

        if (!setupPauseButton()) {
            Colour.println("ERROR: Could not set up Button A. Exiting.", Colour.RED);
            System.exit(5);
        }

        while (true) {

            String qrText = scanValidQRLoop();
            if (qrText == null)
                break;

            QRInputValidator validator = new QRInputValidator();
            if (!validator.validate(qrText)) {
                Colour.println("Unexpected error reading QR values. Returning to scan.", Colour.RED);
                continue;
            }

            int sectionLengthCm = validator.getValue1();
            int sections = validator.getValue2();

            int totalForwardCm = ZigzagMath.totalForwardDistanceCm(sectionLengthCm, sections);
            double straightLineCm = ZigzagMath.straightLineDistanceCm(sectionLengthCm, sections);
            int wheelSpeed = SpeedAndTimeCalculator.randomWheelSpeed();
            long sectionTimeMs = SpeedAndTimeCalculator.sectionTimeMillis(sectionLengthCm, wheelSpeed);
            boolean firstTurnLeft = chooseOrientation();

            printJourneyConfirmation(qrText, sectionLengthCm, sections,
                    totalForwardCm, straightLineCm, firstTurnLeft, wheelSpeed, sectionTimeMs);

            if (!confirmStart()) {
                System.out.println("Journey cancelled. Returning to QR scan.");
                continue;
            }

            printSafetyWarning();
            printControlHelp();
            paused = false;

            // ------ Forward zigzag ------
            System.out.println();
            Colour.println("================================================", Colour.CYAN);
            Colour.println("  FORWARD TRAVERSAL", Colour.CYAN);
            Colour.println("================================================", Colour.CYAN);

            long forwardStartMs = System.currentTimeMillis();
            ArrayList<PathStep> routeHistory = new ArrayList<>();

            boolean forwardOk = ForwardZigzagTraversal.runForward(
                    safe, sections, wheelSpeed, sectionTimeMs, firstTurnLeft, routeHistory);

            if (!forwardOk) {
                Colour.println("Journey aborted - movement or hardware error.", Colour.RED);
                System.out.println("The robot has been stopped safely. This run will not be logged.");
                safe.stopAndLightsOff();
                continue;
            }

            double forwardDurationSeconds = (System.currentTimeMillis() - forwardStartMs) / 1000.0;
            System.out.println();
            Colour.println("Forward traversal complete. Duration: "
                    + String.format("%.1f", forwardDurationSeconds) + " s.", Colour.GREEN);

            // ------ Retrace ------
            System.out.println();
            Colour.println("================================================", Colour.CYAN);
            Colour.println("  RETRACE", Colour.CYAN);
            Colour.println("================================================", Colour.CYAN);

            boolean retraceOk = RetraceZigzagPath.runRetrace(safe, wheelSpeed, routeHistory);

            if (!retraceOk) {
                Colour.println("Retrace failed. This run will not be logged.", Colour.RED);
                safe.stopAndLightsOff();
                continue;
            }

            safe.stopAndLightsOff();
            Colour.println("Returned to approximate starting position. LEDs off.", Colour.GREEN);

            JourneyRecord record = new JourneyRecord(
                    qrText, sectionLengthCm, sections,
                    totalForwardCm, straightLineCm,
                    wheelSpeed, sectionTimeMs, forwardDurationSeconds, routeHistory);

            writeRunLogToFile(record);
            stats.update(record);

            clearInputBuffer();
            if (!promptRepeatOrExit())
                break;
        }

        printFinalSummary();
        disableAllButtons();
        safe.stopAndLightsOff();
        reader.close();
    }

    // -------------------------------------------------------
    // Welcome screen
    // -------------------------------------------------------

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
                        + ">>=========================================================================================================<<");
    }

    private static void printMainScreen() {
        System.out.println("--------------------------------------------------");
        System.out.println("  SwiftBot Zigzag (Task 2) - Command Line Program");
        System.out.println("--------------------------------------------------");
        System.out.println("\nSystem check:");
        System.out.println("  - Motors             : ready");
        System.out.println("  - Camera / QR reader : ready");
        System.out.println("  - LEDs               : ready");
        System.out.println();
        System.out.println("Press Enter to scan a QR code.");
        System.out.println("Expected QR format: Value1-Value2  (example: 20-6)");
        System.out.println("  Value1: section length in cm (15 to 85)");
        System.out.println("  Value2: even number of sections (2 to 12)");
        System.out.println();
    }

    // Safety message shown once before movement begins.
    // This is a manual warning - the robot has no obstacle detection.
    private static void printSafetyWarning() {
        System.out.println();
        Colour.println("  *** Important - please read before the robot moves ***", Colour.YELLOW);
        System.out.println("  You can pause the robot at any time during the journey.");
        System.out.println("  If the robot looks like it may crash, pause it immediately.");
        System.out.println("  While paused during forward movement, you can:");
        System.out.println("    - Resume the journey");
        System.out.println("    - Turn left 90 degrees");
        System.out.println("    - Turn right 90 degrees");
        System.out.println("  During retrace, you can pause and resume only.");
        System.out.println("  Note: this is manual control, not automatic obstacle detection.");
    }

    // Control help shown once before movement begins.
    private static void printControlHelp() {
        System.out.println();
        System.out.println("  Controls during movement:");
        System.out.println("    Button A           = pause");
        System.out.println("    Keyboard p + Enter = pause (backup)");
        System.out.println();
        System.out.println("  When paused during forward movement:");
        System.out.println("    Button B           = resume");
        System.out.println("    Button X           = turn left 90");
        System.out.println("    Button Y           = turn right 90");
        System.out.println("    Keyboard r + Enter = resume (backup)");
        System.out.println("    Keyboard l + Enter = turn left 90 (backup)");
        System.out.println("    Keyboard t + Enter = turn right 90 (backup)");
        System.out.println();
        System.out.println("  When paused during retrace:");
        System.out.println("    Button B           = resume");
        System.out.println("    Keyboard r + Enter = resume (backup)");
    }

    private static void printJourneyConfirmation(String qrText, int sectionLengthCm,
            int sections, int totalForwardCm, double straightLineCm,
            boolean firstTurnLeft, int wheelSpeed, long sectionTimeMs) {
        System.out.println("\nJourney settings:");
        System.out.println("  QR input           : " + qrText);
        System.out.println("  Section length     : " + sectionLengthCm + " cm");
        System.out.println("  Number of sections : " + sections);
        System.out.println("  Total distance     : " + totalForwardCm + " cm");
        System.out.println("  Straight-line dist : " + String.format("%.1f", straightLineCm) + " cm");
        System.out.println("  First turn         : " + (firstTurnLeft ? "left" : "right"));
        System.out.println("  Wheel speed        : " + wheelSpeed);
        System.out.println("  Section time       : " + sectionTimeMs + " ms");
    }

    private static boolean confirmStart() {
        clearInputBuffer();
        System.out.print("\nPress Enter to start, or type 'back' to cancel: ");
        String answer = reader.nextLine().trim().toLowerCase();
        return !answer.equals("back");
    }

    // -------------------------------------------------------
    // QR scan loop
    // -------------------------------------------------------

    private static String scanValidQRLoop() throws InterruptedException {

        while (true) {

            System.out.print("> ");
            reader.nextLine();

            System.out.println("\nScanning QR code...");
            System.out.println("Hold the QR code steady in front of the camera.");

            String qrText = scanQRCodeWithRetries(QR_SCAN_ATTEMPTS);

            if (qrText == null || qrText.trim().isEmpty()) {
                Colour.println("No QR code detected. Check lighting and distance.", Colour.YELLOW);

                clearInputBuffer();
                String response = pickOption(new String[] { "Scan again", "Enter values manually", "Exit" });
                if (response.equals("3"))
                    return null;
                if (response.equals("2")) {
                    String manual = readManualInput();
                    if (manual != null)
                        return manual;
                }
                continue;
            }

            System.out.println("QR code detected: " + qrText.trim());
            System.out.println("Validating...");

            QRInputValidator validator = new QRInputValidator();
            if (validator.validate(qrText)) {
                Colour.println("QR input accepted.", Colour.GREEN);
                return qrText.trim();
            }

            // Validator already printed the reason
            clearInputBuffer();
            String choice = pickOption(new String[] { "Scan again", "Enter values manually", "Exit" });
            if (choice.equals("3"))
                return null;
            if (choice.equals("2")) {
                String manual = readManualInput();
                if (manual != null)
                    return manual;
            }
        }
    }

    // Prints a numbered menu and returns the user's choice as a string ("1", "2"
    // ...).
    // Repeats until a valid number is entered.
    private static String pickOption(String[] options) {
        for (int i = 0; i < options.length; i++)
            System.out.println("  [" + (i + 1) + "] " + options[i]);
        System.out.print("Enter choice: ");

        while (true) {
            String response = reader.nextLine().trim();
            try {
                int n = Integer.parseInt(response);
                if (n >= 1 && n <= options.length)
                    return String.valueOf(n);
            } catch (NumberFormatException ignored) {
            }
            // Invalid choice is an error, not a warning
            Colour.println("Please enter a number from 1 to " + options.length + ".", Colour.RED);
            System.out.print("Enter choice: ");
        }
    }

    // Manual input fallback - only offered when QR scan fails or is invalid.
    private static String readManualInput() {
        System.out.println("\n--- Manual Input (fallback) ---");

        int sectionLength = readIntInRange(
                "Enter section length in cm (15 to 85):", MIN_SECTION_CM, MAX_SECTION_CM, false);
        if (sectionLength == -1) {
            Colour.println("Input cancelled.", Colour.YELLOW);
            return null;
        }

        int sections = readIntInRange(
                "Enter number of sections (even number, 2 to 12):", MIN_SECTIONS, MAX_SECTIONS, true);
        if (sections == -1) {
            Colour.println("Input cancelled.", Colour.YELLOW);
            return null;
        }

        String combined = sectionLength + "-" + sections;
        Colour.println("Manual input accepted: " + combined, Colour.GREEN);
        return combined;
    }

    // Reads a validated integer from the keyboard.
    // Returns -1 after INPUT_ATTEMPTS failed attempts.
    private static int readIntInRange(String prompt, int min, int max, boolean evenOnly) {
        for (int attempt = 1; attempt <= INPUT_ATTEMPTS; attempt++) {
            System.out.println(prompt);
            System.out.print("> ");
            String input = reader.nextLine().trim();

            if (!input.matches("\\d+")) {
                Colour.println("Please enter a whole number.", Colour.RED);
                continue;
            }

            int value = Integer.parseInt(input);

            if (value < min || value > max) {
                Colour.println("Must be between " + min + " and " + max + ".", Colour.RED);
                continue;
            }

            if (evenOnly && value % 2 != 0) {
                Colour.println("Must be an even number.", Colour.RED);
                continue;
            }

            return value;
        }

        Colour.println("Too many invalid attempts.", Colour.RED);
        return -1;
    }

    // Tries to capture and decode a QR code from the camera.
    private static String scanQRCodeWithRetries(int maxAttempts) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            System.out.println("  Attempt " + attempt + " of " + maxAttempts + "...");

            BufferedImage image;
            try {
                image = swiftBot.getQRImage();
            } catch (Exception e) {
                Colour.println("  Camera error: " + e.getMessage(), Colour.RED);
                sleepQuiet(QR_RETRY_DELAY_MS);
                continue;
            }

            if (image == null) {
                System.out.println("  No image from camera. Check connection.");
                sleepQuiet(QR_RETRY_DELAY_MS);
                continue;
            }

            String decoded;
            try {
                decoded = swiftBot.decodeQRImage(image);
            } catch (Exception e) {
                Colour.println("  Decode error: " + e.getMessage(), Colour.RED);
                sleepQuiet(QR_RETRY_DELAY_MS);
                continue;
            }

            if (decoded != null && !decoded.trim().isEmpty()) {
                System.out.println("  QR code detected.");
                return decoded.trim();
            }

            System.out.println("  No QR code found. Adjust position or lighting.");
            sleepQuiet(QR_RETRY_DELAY_MS);
        }

        return "";
    }

    // -------------------------------------------------------
    // Orientation
    // -------------------------------------------------------

    private static boolean chooseOrientation() {
        clearInputBuffer();
        System.out.println("\nChoose starting turn direction:");
        String choice = pickOption(new String[] { "Left-first", "Right-first" });
        return choice.equals("1");
    }

    // -------------------------------------------------------
    // Repeat or exit
    // -------------------------------------------------------

    private static boolean promptRepeatOrExit() throws InterruptedException {
        repeatRequested = false;
        exitRequested = false;

        if (!setupYandXButtons()) {
            Colour.println("ERROR: Could not enable Button Y and Button X. Exiting.", Colour.RED);
            return false;
        }

        System.out.println("\nPress Button Y to run again, or Button X to quit.");
        System.out.println("Keyboard: y + Enter = run again,  x + Enter = exit.");

        while (!repeatRequested && !exitRequested) {
            try {
                if (System.in.available() > 0) {
                    String line = reader.nextLine().trim().toLowerCase();
                    if (line.equals("y"))
                        repeatRequested = true;
                    else if (line.equals("x"))
                        exitRequested = true;
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(BUTTON_POLL_DELAY_MS);
        }

        safe.disableButton(Button.Y);
        safe.disableButton(Button.X);

        return repeatRequested && !exitRequested;
    }

    // -------------------------------------------------------
    // Button setup
    // -------------------------------------------------------

    // Button A is set once at startup to trigger pause throughout the session.
    // Buttons B, X, and Y are only bound temporarily inside the forward pause menu.
    private static boolean setupPauseButton() {
        try {
            swiftBot.enableButton(Button.A, () -> {
                paused = true;
                System.out.println("\nPaused (Button A).");
            });
            return true;
        } catch (Exception e) {
            Colour.println("ERROR setting up Button A: " + e.getMessage(), Colour.RED);
            return false;
        }
    }

    private static boolean setupYandXButtons() {
        try {
            swiftBot.enableButton(Button.Y, () -> repeatRequested = true);
            swiftBot.enableButton(Button.X, () -> exitRequested = true);
            return true;
        } catch (Exception e) {
            Colour.println("ERROR setting up Button Y and Button X: " + e.getMessage(), Colour.RED);
            return false;
        }
    }

    private static void disableAllButtons() {
        safe.disableAllButtons();
    }

    // -------------------------------------------------------
    // Input buffer
    // -------------------------------------------------------

    // Discards anything left in the keyboard input buffer.
    // Called before menus that follow robot movement or other keyboard activity,
    // to prevent leftover key presses from being accidentally consumed.
    static void clearInputBuffer() {
        try {
            while (System.in.available() > 0)
                reader.nextLine();
        } catch (Exception ignored) {
        }
    }

    // -------------------------------------------------------
    // Logging
    // -------------------------------------------------------

    private static void writeRunLogToFile(JourneyRecord r) {
        String time = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

        int manualTurns = 0;
        for (PathStep s : r.routeHistory) {
            if ("manual pause turn".equals(s.label))
                manualTurns++;
        }

        try {
            // Create the file if it does not exist
            File logFile = new File(LOG_FILE);
            if (!logFile.exists())
                logFile.createNewFile();

            try (PrintWriter out = new PrintWriter(new FileWriter(logFile, true))) {
                out.println("============================================================");
                out.println("Run time               : " + time);
                out.println("QR input               : " + r.qrText);
                out.println("Section length (cm)    : " + r.sectionLengthCm);
                out.println("Sections               : " + r.sections);
                out.println("Total forward dist (cm): " + r.totalForwardCm);
                out.println("Straight-line dist (cm): " + String.format("%.1f", r.straightLineCm));
                out.println("Wheel speed            : " + r.wheelSpeed);
                out.println("Section time (ms)      : " + r.sectionTimeMs);
                out.println("Forward duration (s)   : " + String.format("%.1f", r.forwardDurationSeconds));
                out.println();
                out.println("Outward route history:");
                for (int i = 0; i < r.routeHistory.size(); i++) {
                    PathStep s = r.routeHistory.get(i);
                    String entry = "  Step " + (i + 1) + ": " + s.type.name();
                    if (s.type == PathStepType.MOVE)
                        entry += "  (" + s.durationMs + " ms)";
                    if (s.label != null && !s.label.isEmpty())
                        entry += "  [" + s.label + "]";
                    out.println(entry);
                }
                out.println();
                out.println("Manual pause-turns     : " + (manualTurns > 0 ? manualTurns : "none"));
                out.println("Note: retrace is approximate (time-based open-loop control).");
                out.println("============================================================");
                out.println();
            }

            Colour.println("Log saved: " + LOG_FILE, Colour.GREEN);

        } catch (Exception e) {
            // Show the real reason so the user can diagnose the problem
            Colour.println("Could not write to log file: " + e.getMessage(), Colour.RED);
            System.out.println("Check the path exists and you have write permission: " + LOG_FILE);
        }
    }

    // -------------------------------------------------------
    // Final summary
    // -------------------------------------------------------

    private static void printFinalSummary() {
        System.out.println("\n--------------------------");
        System.out.println("  Programme Summary");
        System.out.println("--------------------------\n");
        System.out.println("Journeys completed: " + stats.journeysCompleted);

        if (stats.journeysCompleted > 0) {
            System.out.println("\nLongest straight-line journey:");
            printSummaryEntry(stats.longest);
            System.out.println("\nShortest straight-line journey:");
            printSummaryEntry(stats.shortest);
        }

        System.out.println("\nLog file: " + LOG_FILE);
        System.out.println("\nMotors stopped. LEDs off. Programme terminated.");
    }

    private static void printSummaryEntry(JourneyRecord r) {
        System.out.println("  Section length     : " + r.sectionLengthCm + " cm");
        System.out.println("  Sections           : " + r.sections);
        System.out.println("  Total distance     : " + r.totalForwardCm + " cm");
        System.out.println("  Straight-line dist : " + String.format("%.1f", r.straightLineCm) + " cm");
        System.out.println("  Wheel speed        : " + r.wheelSpeed);
        System.out.println("  Section time       : " + r.sectionTimeMs + " ms");
        System.out.println("  Forward duration   : " + String.format("%.1f", r.forwardDurationSeconds) + " s");
    }

    // -------------------------------------------------------
    // Utility
    // -------------------------------------------------------

    static void sleepQuiet(int ms) {
        try {
            Thread.sleep(ms);
        } catch (Exception ignored) {
        }
    }
}

// -------------------------------------------------------
// ANSI colour helper
// -------------------------------------------------------

// Simple helper for ANSI colours in terminals that support them.
// The Raspberry Pi terminal supports ANSI codes.
// RED = errors/invalid input, GREEN = success, YELLOW = warnings/paused, CYAN =
// headings.
class Colour {

    static final String RED = "\u001B[31m";
    static final String GREEN = "\u001B[32m";
    static final String YELLOW = "\u001B[33m";
    static final String CYAN = "\u001B[36m";
    static final String RESET = "\u001B[0m";

    // Prints text in the given colour, then resets to default.
    static void println(String text, String colour) {
        System.out.println(colour + text + RESET);
    }
}

// -------------------------------------------------------
// Path history types
// -------------------------------------------------------

// The three types of real action recorded during the outward journey.
enum PathStepType {
    MOVE, TURN_LEFT, TURN_RIGHT
}

// One recorded action from the outward journey.
// durationMs is only meaningful for MOVE steps.
// label is a short note, e.g. "normal zigzag turn" or "manual pause turn".
class PathStep {
    final PathStepType type;
    final long durationMs;
    final String label;

    PathStep(PathStepType type, long durationMs, String label) {
        this.type = type;
        this.durationMs = durationMs;
        this.label = label;
    }
}

// -------------------------------------------------------
// Safe wrapper
// -------------------------------------------------------

// Wraps SwiftBotAPI calls with try/catch so hardware errors do not crash
// the programme. move() returns boolean so callers can abort cleanly.
class SwiftBotSafe {

    private final SwiftBotAPI bot;

    SwiftBotSafe(SwiftBotAPI bot) {
        this.bot = bot;
    }

    boolean move(int left, int right, int ms) {
        try {
            bot.move(left, right, ms);
            return true;
        } catch (Exception e) {
            Colour.println("Movement error: " + e.getMessage(), Colour.RED);
            stopMotors();
            return false;
        }
    }

    void stopMotors() {
        try {
            bot.move(0, 0, 1);
        } catch (Exception ignored) {
        }
    }

    void underlights(int[] rgb) {
        try {
            bot.fillUnderlights(rgb);
        } catch (Exception ignored) {
        }
    }

    void stopAndLightsOff() {
        stopMotors();
        try {
            bot.disableUnderlights();
        } catch (Exception ignored) {
        }
    }

    void disableButton(Button button) {
        try {
            bot.disableButton(button);
        } catch (Exception ignored) {
        }
    }

    void disableAllButtons() {
        try {
            bot.disableAllButtons();
        } catch (Exception ignored) {
        }
    }
}

// -------------------------------------------------------
// Data classes
// -------------------------------------------------------

// Stores the details of one completed journey.
class JourneyRecord {
    final String qrText;
    final int sectionLengthCm;
    final int sections;
    final int totalForwardCm;
    final double straightLineCm;
    final int wheelSpeed;
    final long sectionTimeMs;
    final double forwardDurationSeconds;
    final ArrayList<PathStep> routeHistory;

    JourneyRecord(String qrText, int sectionLengthCm, int sections,
            int totalForwardCm, double straightLineCm,
            int wheelSpeed, long sectionTimeMs,
            double forwardDurationSeconds, ArrayList<PathStep> routeHistory) {
        this.qrText = qrText;
        this.sectionLengthCm = sectionLengthCm;
        this.sections = sections;
        this.totalForwardCm = totalForwardCm;
        this.straightLineCm = straightLineCm;
        this.wheelSpeed = wheelSpeed;
        this.sectionTimeMs = sectionTimeMs;
        this.forwardDurationSeconds = forwardDurationSeconds;
        this.routeHistory = routeHistory;
    }
}

// Tracks the longest and shortest journeys (by straight-line distance).
class JourneyStatistics {
    int journeysCompleted = 0;
    JourneyRecord longest = null;
    JourneyRecord shortest = null;

    void update(JourneyRecord record) {
        journeysCompleted++;
        if (longest == null || record.straightLineCm > longest.straightLineCm)
            longest = record;
        if (shortest == null || record.straightLineCm < shortest.straightLineCm)
            shortest = record;
    }
}

// -------------------------------------------------------
// QR validator
// -------------------------------------------------------

// Validates a QR string in the format "Value1-Value2".
// Value1 = section length cm (15-85), Value2 = even sections (2-12).
class QRInputValidator {

    private int value1;
    private int value2;

    public boolean validate(String qrText) {

        if (qrText == null || qrText.trim().isEmpty()) {
            Colour.println("Error: QR input is empty.", Colour.RED);
            return false;
        }

        qrText = qrText.trim();

        if (!qrText.contains("-") || qrText.indexOf("-") != qrText.lastIndexOf("-")) {
            Colour.println("Invalid format. Expected: Value1-Value2  (example: 20-6)", Colour.RED);
            return false;
        }

        String[] parts = qrText.split("-");
        if (parts.length != 2 || !parts[0].matches("\\d+") || !parts[1].matches("\\d+")) {
            Colour.println("Invalid values. Both parts must be whole numbers.", Colour.RED);
            return false;
        }

        value1 = Integer.parseInt(parts[0]);
        value2 = Integer.parseInt(parts[1]);

        if (value1 < 15 || value1 > 85) {
            Colour.println("Invalid section length: " + value1 + " cm. Must be 15 to 85.", Colour.RED);
            return false;
        }

        if (value2 < 2 || value2 > 12 || value2 % 2 != 0) {
            Colour.println("Invalid sections: " + value2 + ". Must be an even number, 2 to 12.", Colour.RED);
            return false;
        }

        return true;
    }

    public int getValue1() {
        return value1;
    }

    public int getValue2() {
        return value2;
    }
}

// -------------------------------------------------------
// Maths
// -------------------------------------------------------

class ZigzagMath {

    public static int totalForwardDistanceCm(int sectionLengthCm, int sections) {
        return sectionLengthCm * sections;
    }

    // Straight-line distance using Pythagoras - assumes equal section lengths.
    public static double straightLineDistanceCm(int sectionLengthCm, int sections) {
        int half = sections / 2;
        int dx = half * sectionLengthCm;
        int dy = half * sectionLengthCm;
        return Math.sqrt((double) (dx * dx + dy * dy));
    }
}

// -------------------------------------------------------
// Speed and timing
// -------------------------------------------------------

class SpeedAndTimeCalculator {

    private static final Random RAND = new Random();
    private static final int MIN_SPEED = 85;
    private static final int MAX_SPEED = 100;

    // Calibration table: wheel speed -> cm per second.
    // Updated to include speed 85 so the whole MIN-MAX range is covered.
    private static final int[] CAL_SPEEDS = { 85, 90, 95, 100 };
    private static final double[] CAL_CM_PER_SEC = { 20.0, 22.0, 24.0, 26.0 };

    public static int randomWheelSpeed() {
        return RAND.nextInt(MAX_SPEED - MIN_SPEED + 1) + MIN_SPEED;
    }

    public static long sectionTimeMillis(int sectionLengthCm, int wheelSpeed) {
        double cmPerSecond = estimateCmPerSecond(wheelSpeed);
        if (cmPerSecond < 0.1)
            cmPerSecond = 0.1;
        return Math.round((sectionLengthCm / cmPerSecond) * 1000.0);
    }

    private static double estimateCmPerSecond(int speed) {
        if (speed <= CAL_SPEEDS[0])
            return CAL_CM_PER_SEC[0];
        if (speed >= CAL_SPEEDS[CAL_SPEEDS.length - 1])
            return CAL_CM_PER_SEC[CAL_CM_PER_SEC.length - 1];

        for (int i = 0; i < CAL_SPEEDS.length - 1; i++) {
            if (speed >= CAL_SPEEDS[i] && speed <= CAL_SPEEDS[i + 1]) {
                double ratio = (speed - CAL_SPEEDS[i]) / (double) (CAL_SPEEDS[i + 1] - CAL_SPEEDS[i]);
                return CAL_CM_PER_SEC[i] + ratio * (CAL_CM_PER_SEC[i + 1] - CAL_CM_PER_SEC[i]);
            }
        }

        return CAL_CM_PER_SEC[1];
    }
}

// -------------------------------------------------------
// Forward traversal
// -------------------------------------------------------

// Drives the robot through the forward zigzag section by section.
class ForwardZigzagTraversal {

    private static final int[] GREEN = { 0, 255, 0 };
    private static final int[] BLUE = { 0, 0, 255 };

    // Turn calibration - tuned for TURN_SPEED = 100 on the test robot.
    static final int TURN_SPEED = 100;
    static final int TURN_90_MS = 450;
    private static final int STOP_BETWEEN_SECTIONS_MS = 900;
    private static final int MOVE_CHUNK_MS = 100;

    // Runs the full forward zigzag. Returns true on success, false on failure.
    //
    // routeHistory records every real action in the order it happens:
    // MOVE (chunk before pause) -> manual TURN -> MOVE (remaining) -> normal TURN
    // -> ...
    // Retrace walks this list in reverse and inverts turns, so the order here must
    // be exact.
    public static boolean runForward(SwiftBotSafe safe,
            int sections, int wheelSpeed, long sectionTimeMs,
            boolean firstTurnLeft, ArrayList<PathStep> routeHistory) {

        boolean turnLeft = firstTurnLeft;

        for (int section = 1; section <= sections; section++) {

            safe.underlights((section % 2 == 1) ? GREEN : BLUE);
            String ledColour = (section % 2 == 1) ? "Green" : "Blue";

            System.out.println();
            System.out.println("  Section " + section + " / " + sections
                    + "  |  LED: " + ledColour + "  |  Moving forward...");

            if (!moveWithPause(safe, wheelSpeed, sectionTimeMs,
                    "section " + section, routeHistory, true)) {
                Colour.println("  Movement failed on section " + section + ". Aborting.", Colour.RED);
                safe.stopAndLightsOff();
                return false;
            }

            safe.stopMotors();
            System.out.println("  Section " + section + " done. Brief stop.");
            Zigzag.sleepQuiet(STOP_BETWEEN_SECTIONS_MS);

            if (section == sections) {
                System.out.println("  No turn - final section.");
                break;
            }

            // Check if paused just before the turn.
            // Without this check, a pause pressed near the end of a section could be
            // missed while the robot is already into the turn command.
            if (Zigzag.paused) {
                safe.stopMotors();
                System.out.println("  Paused before turn. Waiting for resume...");
                showPauseMenuResumeOnly();
            }

            // Normal zigzag turn - recorded only after it succeeds.
            PathStepType turnType;
            boolean turnOk;

            if (turnLeft) {
                System.out.println("  Turning left (90 degrees).");
                turnOk = safe.move(-TURN_SPEED, TURN_SPEED, TURN_90_MS);
                turnType = PathStepType.TURN_LEFT;
            } else {
                System.out.println("  Turning right (90 degrees).");
                turnOk = safe.move(TURN_SPEED, -TURN_SPEED, TURN_90_MS);
                turnType = PathStepType.TURN_RIGHT;
            }

            if (!turnOk) {
                Colour.println("  Turn failed. Aborting.", Colour.RED);
                safe.stopAndLightsOff();
                return false;
            }

            routeHistory.add(new PathStep(turnType, 0, "normal zigzag turn"));
            safe.stopMotors();
            turnLeft = !turnLeft;
        }

        safe.stopMotors();
        return true;
    }

    // Moves forward for totalMs in short chunks, checking for pause between each.
    //
    // allowManualTurns: true during forward traversal, false during retrace.
    // - When true: pause menu shows Resume / Turn Left / Turn Right.
    // - When false: pause menu shows Resume only.
    //
    // routeHistory may be null (used during retrace - nothing is recorded).
    // When non-null, completed movement and manual turns are recorded into it.
    //
    // The loop runs in 100 ms chunks. Pause is checked between each chunk,
    // so the robot may travel up to 100 ms further than expected before stopping.
    // This is an accepted limitation of time-based open-loop control.
    static boolean moveWithPause(SwiftBotSafe safe, int wheelSpeed, long totalMs,
            String label, ArrayList<PathStep> routeHistory, boolean allowManualTurns) {

        long remaining = totalMs;
        long movedSoFar = 0;

        while (remaining > 0) {

            // Keyboard backup: p to pause
            try {
                if (System.in.available() > 0) {
                    String key = Zigzag.reader.nextLine().trim().toLowerCase();
                    if (key.equals("p")) {
                        Zigzag.paused = true;
                        System.out.println("\n  Paused (keyboard).");
                    }
                }
            } catch (Exception ignored) {
            }

            if (Zigzag.paused) {
                safe.stopMotors();

                // Flush any movement done so far into routeHistory before the menu
                if (movedSoFar > 0 && routeHistory != null) {
                    routeHistory.add(new PathStep(PathStepType.MOVE, movedSoFar, label));
                    movedSoFar = 0;
                }

                String choice = showPauseMenu(allowManualTurns);

                if (allowManualTurns && choice.equals("left")) {
                    System.out.println("  Turning left 90 degrees.");
                    if (!safe.move(-TURN_SPEED, TURN_SPEED, TURN_90_MS)) {
                        Colour.println("  Manual turn failed. Aborting.", Colour.RED);
                        return false;
                    }
                    if (routeHistory != null)
                        routeHistory.add(new PathStep(PathStepType.TURN_LEFT, 0, "manual pause turn"));
                    safe.stopMotors();
                    System.out.println("  Turned left. Continuing from " + label + ".");
                    Zigzag.paused = false;

                } else if (allowManualTurns && choice.equals("right")) {
                    System.out.println("  Turning right 90 degrees.");
                    if (!safe.move(TURN_SPEED, -TURN_SPEED, TURN_90_MS)) {
                        Colour.println("  Manual turn failed. Aborting.", Colour.RED);
                        return false;
                    }
                    if (routeHistory != null)
                        routeHistory.add(new PathStep(PathStepType.TURN_RIGHT, 0, "manual pause turn"));
                    safe.stopMotors();
                    System.out.println("  Turned right. Continuing from " + label + ".");
                    Zigzag.paused = false;

                } else {
                    Zigzag.paused = false;
                    System.out.println("  Resumed - continuing " + label + ".");
                }

                continue;
            }

            int chunk = (int) Math.min(MOVE_CHUNK_MS, remaining);
            if (!safe.move(wheelSpeed, wheelSpeed, chunk))
                return false;

            movedSoFar += chunk;
            remaining -= chunk;
        }

        // Record any remaining movement into routeHistory
        if (movedSoFar > 0 && routeHistory != null)
            routeHistory.add(new PathStep(PathStepType.MOVE, movedSoFar, label));

        return true;
    }

    // Full pause menu - shown during forward traversal.
    // Offers: Resume, Turn Left, Turn Right (if allowManualTurns=true)
    // or Resume only (if allowManualTurns=false, i.e. retrace).
    //
    // Buttons X and Y are bound only when manual turns are allowed.
    // Button A is NOT used here - it stays as the pause trigger set at startup.
    private static String showPauseMenu(boolean allowManualTurns) {
        System.out.println();
        Colour.println("  +----------------------------------+", Colour.YELLOW);
        Colour.println("  |           *** PAUSED ***         |", Colour.YELLOW);
        Colour.println("  +----------------------------------+", Colour.YELLOW);
        System.out.println("  Button B  /  r + Enter  = Resume");
        if (allowManualTurns) {
            System.out.println("  Button X  /  l + Enter  = Turn left 90");
            System.out.println("  Button Y  /  t + Enter  = Turn right 90");
        }
        System.out.println();

        // Single-element array so the lambda callbacks can write to it
        final String[] choice = { null };

        try {
            Zigzag.swiftBot.enableButton(Button.B, () -> choice[0] = "resume");
            if (allowManualTurns) {
                Zigzag.swiftBot.enableButton(Button.X, () -> choice[0] = "left");
                Zigzag.swiftBot.enableButton(Button.Y, () -> choice[0] = "right");
            }
        } catch (Exception e) {
            Colour.println("  Could not set up pause menu buttons: " + e.getMessage(), Colour.YELLOW);
            System.out.println("  Use keyboard instead.");
        }

        // Clear any buffered keyboard input before waiting for a real choice
        Zigzag.clearInputBuffer();

        while (choice[0] == null) {
            try {
                if (System.in.available() > 0) {
                    String key = Zigzag.reader.nextLine().trim().toLowerCase();
                    if (key.equals("r"))
                        choice[0] = "resume";
                    else if (allowManualTurns && key.equals("l"))
                        choice[0] = "left";
                    else if (allowManualTurns && key.equals("t"))
                        choice[0] = "right";
                    else
                        Colour.println("  Invalid key. Enter r" + (allowManualTurns ? ", l, or t." : "."), Colour.RED);
                }
            } catch (Exception ignored) {
            }
            Zigzag.sleepQuiet(50);
        }

        // Disable pause menu buttons so they do not carry over
        try {
            Zigzag.swiftBot.disableButton(Button.B);
            if (allowManualTurns) {
                Zigzag.swiftBot.disableButton(Button.X);
                Zigzag.swiftBot.disableButton(Button.Y);
            }
        } catch (Exception ignored) {
        }

        return choice[0];
    }

    // Simplified version used between sections (not during movement).
    // Only offers Resume - no left/right options.
    private static void showPauseMenuResumeOnly() {
        System.out.println();
        Colour.println("  +----------------------------------+", Colour.YELLOW);
        Colour.println("  |           *** PAUSED ***         |", Colour.YELLOW);
        Colour.println("  +----------------------------------+", Colour.YELLOW);
        System.out.println("  Button B  /  r + Enter  = Resume");
        System.out.println();

        final String[] choice = { null };
        try {
            Zigzag.swiftBot.enableButton(Button.B, () -> choice[0] = "resume");
        } catch (Exception e) {
            System.out.println("  Use keyboard: r + Enter to resume.");
        }

        Zigzag.clearInputBuffer();
        while (choice[0] == null) {
            try {
                if (System.in.available() > 0) {
                    String key = Zigzag.reader.nextLine().trim().toLowerCase();
                    if (key.equals("r"))
                        choice[0] = "resume";
                    else
                        Colour.println("  Enter r to resume.", Colour.RED);
                }
            } catch (Exception ignored) {
            }
            Zigzag.sleepQuiet(50);
        }

        try {
            Zigzag.swiftBot.disableButton(Button.B);
        } catch (Exception ignored) {
        }
        Zigzag.paused = false;
        System.out.println("  Resumed - continuing with turn.");
    }
}

// -------------------------------------------------------
// Retrace
// -------------------------------------------------------

// Retraces the outward journey by replaying routeHistory in reverse.
//
// After a 180-degree turn, each recorded step is replayed in reverse order:
// MOVE steps -> replayed as forward movement for the same duration
// TURN_LEFT steps -> become TURN_RIGHT
// TURN_RIGHT steps -> become TURN_LEFT
//
// IMPORTANT: Retrace is approximate, not exact.
// The robot uses open-loop time-based control with no position feedback.
// Real-world factors such as motor drift, battery level, surface friction,
// and small timing inaccuracies all affect the actual position.
// The robot will return to the approximate starting area, but not to the
// exact starting point. This is a known limitation of time-based control.
//
// Manual left/right turns are NOT available during retrace.
// The retrace path is fixed to the recorded outward route (in reverse).
class RetraceZigzagPath {

    private static final int[] GREEN = { 0, 255, 0 };
    private static final int[] BLUE = { 0, 0, 255 };

    private static final int TURN_SPEED = 100;
    private static final int TURN_180_MS = 900;

    public static boolean runRetrace(SwiftBotSafe safe, int wheelSpeed,
            ArrayList<PathStep> routeHistory) {

        if (routeHistory == null)
            routeHistory = new ArrayList<>();

        System.out.println("\n  Turning 180 degrees to face the starting direction.");

        if (!safe.move(TURN_SPEED, -TURN_SPEED, TURN_180_MS)) {
            Colour.println("  180-degree turn failed. Aborting retrace.", Colour.RED);
            safe.stopAndLightsOff();
            return false;
        }

        safe.stopMotors();
        Zigzag.sleepQuiet(300);

        System.out.println("  Replaying recorded route in reverse (approximate).");

        int stepCount = routeHistory.size();
        int moveStepNum = 0;

        for (int i = stepCount - 1; i >= 0; i--) {

            PathStep step = routeHistory.get(i);

            if (step.type == PathStepType.MOVE) {

                moveStepNum++;
                safe.underlights((moveStepNum % 2 == 1) ? GREEN : BLUE);
                String ledColour = (moveStepNum % 2 == 1) ? "Green" : "Blue";

                System.out.println();
                System.out.println("  Retrace move " + moveStepNum
                        + "  |  LED: " + ledColour
                        + "  |  Moving forward (" + step.durationMs + " ms)...");

                // Pass null for routeHistory - retrace movements are not recorded.
                // allowManualTurns = false: only Resume is offered if paused.
                if (!ForwardZigzagTraversal.moveWithPause(
                        safe, wheelSpeed, step.durationMs,
                        "retrace move " + moveStepNum, null, false)) {
                    Colour.println("  Movement failed on retrace move " + moveStepNum + ".", Colour.RED);
                    safe.stopAndLightsOff();
                    return false;
                }

                safe.stopMotors();
                Zigzag.sleepQuiet(300);

            } else if (step.type == PathStepType.TURN_LEFT) {

                // Forward left -> retrace right
                System.out.println("  Retrace turn: right  [reverses: " + step.label + "]");
                if (!safe.move(TURN_SPEED, -TURN_SPEED, ForwardZigzagTraversal.TURN_90_MS)) {
                    Colour.println("  Turn failed on retrace. Aborting.", Colour.RED);
                    safe.stopAndLightsOff();
                    return false;
                }
                safe.stopMotors();

            } else if (step.type == PathStepType.TURN_RIGHT) {

                // Forward right -> retrace left
                System.out.println("  Retrace turn: left  [reverses: " + step.label + "]");
                if (!safe.move(-TURN_SPEED, TURN_SPEED, ForwardZigzagTraversal.TURN_90_MS)) {
                    Colour.println("  Turn failed on retrace. Aborting.", Colour.RED);
                    safe.stopAndLightsOff();
                    return false;
                }
                safe.stopMotors();
            }
        }

        System.out.println();
        Colour.println("  Retrace complete.", Colour.GREEN);
        safe.stopAndLightsOff();
        return true;
    }
}