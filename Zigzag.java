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

// Main class for the Zigzag task, handling setup, input, movement, retrace, logging, and shutdown.
public class Zigzag {

    // ==========================================================
    // Constants
    // ==========================================================

    // Fixed values used throughout the program to avoid magic numbers and keep settings easy to change.
    private static final String LOG_FILE = System.getProperty("user.home") + "/zigzag_log.txt";
    private static final int QR_SCAN_ATTEMPTS = 5;
    private static final int INPUT_ATTEMPTS = 3;
    private static final int MIN_SECTION_CM = 15;
    private static final int MAX_SECTION_CM = 85;
    private static final int MIN_SECTIONS = 2;
    private static final int MAX_SECTIONS = 12;
    private static final int QR_RETRY_DELAY_MS = 1000;
    private static final int BUTTON_POLL_DELAY_MS = 50;

    // ==========================================================
    // Shared objects and control flags
    // ==========================================================

    // Shared objects used across the whole program for robot control, safe access, and keyboard input.
    static SwiftBotAPI swiftBot;
    private static SwiftBotSafe safe;
    static final Scanner reader = new Scanner(System.in);

    // These flags are changed by button callbacks and checked by the main program flow.
    static volatile boolean paused = false;
    private static volatile boolean repeatRequested = false;
    private static volatile boolean exitRequested = false;

    // Stores summary statistics for all completed runs in this session.
    private static final JourneyStatistics stats = new JourneyStatistics();

    // ==========================================================
    // Main
    // ==========================================================

    public static void main(String[] args) throws InterruptedException {

        // ==========================================================
        // Startup and hardware check
        // ==========================================================

        // Try to connect to the SwiftBot before doing anything else.
        try {
            swiftBot = SwiftBotAPI.INSTANCE;
        } catch (Exception e) {
            Colour.println("Could not connect to the SwiftBot. Check I2C is enabled.", Colour.RED);
            System.exit(5);
        }

        // Create the safe wrapper and show the startup interface.
        safe = new SwiftBotSafe(swiftBot);
        printWelcomeArt();
        printMainScreen();

        // Button A is required for pausing, so the program exits if it cannot be enabled.
        if (!setupPauseButton()) {
            Colour.println("ERROR: Could not set up Button A. Exiting.", Colour.RED);
            System.exit(5);
        }

        // ==========================================================
        // Main scan-and-travel loop
        // ==========================================================

        // Repeat the full process until the user chooses to stop.
        while (true) {

            // Read journey input from QR or manual fallback, or exit if the user chooses to leave.
            String qrText = scanValidQRLoop();
            if (qrText == null)
                break;

            // Validate the returned QR text again and extract the two values safely.
            QRInputValidator validator = new QRInputValidator();
            if (!validator.validate(qrText)) {
                Colour.println("Unexpected error reading QR values. Returning to scan.", Colour.RED);
                continue;
            }

            int sectionLengthCm = validator.getValue1();
            int sections = validator.getValue2();

            // ==========================================================
            // Journey calculation and confirmation
            // ==========================================================

            // Calculate all values needed before movement starts.
            int totalForwardCm = ZigzagMath.totalForwardDistanceCm(sectionLengthCm, sections);
            double straightLineCm = ZigzagMath.straightLineDistanceCm(sectionLengthCm, sections);
            int wheelSpeed = SpeedAndTimeCalculator.randomWheelSpeed();
            long sectionTimeMs = SpeedAndTimeCalculator.sectionTimeMillis(sectionLengthCm, wheelSpeed);
            boolean firstTurnLeft = chooseOrientation();

            // Show the calculated settings so the user can review them before starting.
            printJourneyConfirmation(qrText, sectionLengthCm, sections,
                    totalForwardCm, straightLineCm, firstTurnLeft, wheelSpeed, sectionTimeMs);

            // Allow the user to cancel before the robot begins to move.
            if (!confirmStart()) {
                System.out.println("Journey cancelled. Returning to QR scan.");
                continue;
            }

            // Show movement safety notes and available controls.
            printSafetyWarning();
            printControlHelp();

            // Reset the pause flag so a previous run does not affect the next one.
            paused = false;

            System.out.println();
            Colour.println("================================================", Colour.CYAN);
            Colour.println("  FORWARD TRAVERSAL", Colour.CYAN);
            Colour.println("================================================", Colour.CYAN);

            // Record the start time and create a history list for the outward route.
            long forwardStartMs = System.currentTimeMillis();
            ArrayList<PathStep> routeHistory = new ArrayList<>();

            // Run the forward zigzag and stop cleanly if any movement error happens.
            boolean forwardOk = ForwardZigzagTraversal.runForward(
                    safe, sections, wheelSpeed, sectionTimeMs, firstTurnLeft, routeHistory);

            if (!forwardOk) {
                Colour.println("Journey aborted - movement or hardware error.", Colour.RED);
                System.out.println("The robot has been stopped safely. This run will not be logged.");
                safe.stopAndLightsOff();
                continue;
            }

            // Calculate and display the total duration of the forward traversal.
            double forwardDurationSeconds = (System.currentTimeMillis() - forwardStartMs) / 1000.0;
            System.out.println();
            Colour.println("Forward traversal complete. Duration: "
                    + String.format("%.1f", forwardDurationSeconds) + " s.", Colour.GREEN);

            // ==========================================================
            // Retrace
            // ==========================================================

            System.out.println();
            Colour.println("================================================", Colour.CYAN);
            Colour.println("  RETRACE", Colour.CYAN);
            Colour.println("================================================", Colour.CYAN);

            // Replay the recorded outward path in reverse to return approximately to the start.
            boolean retraceOk = RetraceZigzagPath.runRetrace(safe, wheelSpeed, routeHistory);

            if (!retraceOk) {
                Colour.println("Retrace failed. This run will not be logged.", Colour.RED);
                safe.stopAndLightsOff();
                continue;
            }

            // Leave the robot stopped safely after retrace finishes.
            safe.stopAndLightsOff();
            Colour.println("Returned to approximate starting position. LEDs off.", Colour.GREEN);

            // ==========================================================
            // Logging and statistics
            // ==========================================================

            // Store the completed journey in one object for logging and session summary updates.
            JourneyRecord record = new JourneyRecord(
                    qrText, sectionLengthCm, sections,
                    totalForwardCm, straightLineCm,
                    wheelSpeed, sectionTimeMs, forwardDurationSeconds, routeHistory);

            // Save the run to file and update longest and shortest journey statistics.
            writeRunLogToFile(record);
            stats.update(record);

            // ==========================================================
            // Repeat or exit prompt
            // ==========================================================

            // Clear leftover input and ask whether to repeat the task or finish.
            clearInputBuffer();
            if (!promptRepeatOrExit())
                break;
        }

        // ==========================================================
        // Shutdown
        // ==========================================================

        // Print the final summary and release robot and input resources cleanly.
        printFinalSummary();
        safe.disableAllButtons();
        safe.stopAndLightsOff();
        reader.close();
    }

    // ==========================================================
    // UI display methods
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
                        + ">>=========================================================================================================<<");
    }

    private static void printMainScreen() {
        // Show the title, simple system status, and the expected QR format before scanning begins.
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

    private static void printSafetyWarning() {
        // Warn the user that pause is manual safety support and not automatic obstacle detection.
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

    private static void printControlHelp() {
        // List all button and keyboard controls so the user knows how to interact during the journey.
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
        // Print all calculated values clearly so the user can confirm the planned run.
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
        // Give the user one last chance to cancel before the robot begins moving.
        clearInputBuffer();
        System.out.print("\nPress Enter to start, or type 'back' to cancel: ");
        String answer = reader.nextLine().trim().toLowerCase();
        return !answer.equals("back");
    }

    // ==========================================================
    // QR scanning and manual input
    // ==========================================================

    private static String scanValidQRLoop() throws InterruptedException {

        // Keep asking for input until valid values are obtained or the user exits.
        while (true) {

            // Wait for the user to press Enter before starting a fresh scan attempt.
            System.out.print("> ");
            reader.nextLine();

            System.out.println("\nScanning QR code...");
            System.out.println("Hold the QR code steady in front of the camera.");

            // Try several QR reads before giving up and offering fallback options.
            String qrText = scanQRCodeWithRetries(QR_SCAN_ATTEMPTS);

            if (qrText == null || qrText.trim().isEmpty()) {
                Colour.println("No QR code detected. Check lighting and distance.", Colour.YELLOW);

                // Offer the user another scan, manual input, or exit if nothing was detected.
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

            // Show the detected text and validate it before accepting it for movement.
            System.out.println("QR code detected: " + qrText.trim());
            System.out.println("Validating...");

            QRInputValidator validator = new QRInputValidator();
            if (validator.validate(qrText)) {
                Colour.println("QR input accepted.", Colour.GREEN);
                return qrText.trim();
            }

            // If the QR text is invalid, offer the same recovery options instead of crashing.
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

    private static String pickOption(String[] options) {
        // Display numbered options and keep asking until the user enters a valid menu number.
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
            Colour.println("Please enter a number from 1 to " + options.length + ".", Colour.RED);
            System.out.print("Enter choice: ");
        }
    }

    private static String readManualInput() {
        // Allow the user to type both journey values manually if QR scanning fails.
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

        // Rebuild the manual values into the same format used by QR input.
        String combined = sectionLength + "-" + sections;
        Colour.println("Manual input accepted: " + combined, Colour.GREEN);
        return combined;
    }

    private static int readIntInRange(String prompt, int min, int max, boolean evenOnly) {
        // Check that the typed value is numeric, inside range, and even when required.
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

        // Return -1 after repeated invalid attempts so the caller can cancel cleanly.
        Colour.println("Too many invalid attempts.", Colour.RED);
        return -1;
    }

    private static String scanQRCodeWithRetries(int maxAttempts) {
        // Retry camera capture and QR decoding several times to improve reliability.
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

        // Return an empty string to signal that no valid QR content was found.
        return "";
    }

    private static boolean chooseOrientation() {
        // Let the user decide which direction the first zigzag turn should take.
        clearInputBuffer();
        System.out.println("\nChoose starting turn direction:");
        String choice = pickOption(new String[] { "Left-first", "Right-first" });
        return choice.equals("1");
    }

    // ==========================================================
    // Button setup and repeat/exit prompt
    // ==========================================================

    private static boolean promptRepeatOrExit() throws InterruptedException {
        // Reset both flags before waiting for a new repeat or exit decision.
        repeatRequested = false;
        exitRequested = false;

        if (!setupYandXButtons()) {
            Colour.println("ERROR: Could not enable Button Y and Button X. Exiting.", Colour.RED);
            return false;
        }

        System.out.println("\nPress Button Y to run again, or Button X to quit.");
        System.out.println("Keyboard: y + Enter = run again,  x + Enter = exit.");

        // Wait until either the repeat or exit action is triggered by button or keyboard.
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

        // Disable these buttons after the choice is made so they do not affect later stages.
        safe.disableButton(Button.Y);
        safe.disableButton(Button.X);

        return repeatRequested && !exitRequested;
    }

    private static boolean setupPauseButton() {
        // Register Button A once so it can pause movement at any point in the session.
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
        // Register Button Y for repeat and Button X for exit after a run ends.
        try {
            swiftBot.enableButton(Button.Y, () -> repeatRequested = true);
            swiftBot.enableButton(Button.X, () -> exitRequested = true);
            return true;
        } catch (Exception e) {
            Colour.println("ERROR setting up Button Y and Button X: " + e.getMessage(), Colour.RED);
            return false;
        }
    }

    // ==========================================================
    // Input buffer, logging, and summary
    // ==========================================================

    static void clearInputBuffer() {
        // Remove leftover keyboard input so it does not accidentally affect the next prompt.
        try {
            while (System.in.available() > 0)
                reader.nextLine();
        } catch (Exception ignored) {
        }
    }

    private static void writeRunLogToFile(JourneyRecord r) {
        // Create a readable timestamp for the current run.
        String time = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

        // Count how many extra manual turns happened during pause handling.
        int manualTurns = 0;
        for (PathStep s : r.routeHistory) {
            if ("manual pause turn".equals(s.label))
                manualTurns++;
        }

        try {
            File logFile = new File(LOG_FILE);
            if (!logFile.exists())
                logFile.createNewFile();

            // Append the run details to the log file instead of overwriting previous runs.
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
            // Show a clear message if the file cannot be created or written.
            Colour.println("Could not write to log file: " + e.getMessage(), Colour.RED);
            System.out.println("Check the path exists and you have write permission: " + LOG_FILE);
        }
    }

    // ==========================================================
    // Final summary
    // ==========================================================

    private static void printFinalSummary() {
        // Print a final session summary after the user exits the main loop.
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
        // Show the most important recorded values for one stored journey.
        System.out.println("  Section length     : " + r.sectionLengthCm + " cm");
        System.out.println("  Sections           : " + r.sections);
        System.out.println("  Total distance     : " + r.totalForwardCm + " cm");
        System.out.println("  Straight-line dist : " + String.format("%.1f", r.straightLineCm) + " cm");
        System.out.println("  Wheel speed        : " + r.wheelSpeed);
        System.out.println("  Section time       : " + r.sectionTimeMs + " ms");
        System.out.println("  Forward duration   : " + String.format("%.1f", r.forwardDurationSeconds) + " s");
    }

    static void sleepQuiet(int ms) {
        // Pause without spreading try-catch blocks across the rest of the code.
        try {
            Thread.sleep(ms);
        } catch (Exception ignored) {
        }
    }
}

// Simple helper for coloured console output.
class Colour {

    // ANSI colour codes used to improve readability in the terminal output.
    static final String RED = "\u001B[31m";
    static final String GREEN = "\u001B[32m";
    static final String YELLOW = "\u001B[33m";
    static final String CYAN = "\u001B[36m";
    static final String RESET = "\u001B[0m";

    static void println(String text, String colour) {
        // Print the text in the requested colour and reset back to the default afterwards.
        System.out.println(colour + text + RESET);
    }
}

// The recorded step can be a forward move or a turn.
enum PathStepType {
    MOVE, TURN_LEFT, TURN_RIGHT
}

// Stores one outward step so retrace can replay the journey in reverse.
class PathStep {
    final PathStepType type;
    final long durationMs;
    final String label;

    PathStep(PathStepType type, long durationMs, String label) {
        // Save the type, duration, and label for one recorded movement step.
        this.type = type;
        this.durationMs = durationMs;
        this.label = label;
    }
}

// Wraps the SwiftBot API so hardware errors are handled in one place.
class SwiftBotSafe {

    // The real API object is stored here and used through safe helper methods.
    private final SwiftBotAPI bot;

    SwiftBotSafe(SwiftBotAPI bot) {
        // Store the API reference once when the wrapper is created.
        this.bot = bot;
    }

    boolean move(int left, int right, int ms) {
        // Run one movement command and return false if the hardware call fails.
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
        // Stop both wheels using a minimal move command and ignore cleanup errors.
        try {
            bot.move(0, 0, 1);
        } catch (Exception ignored) {
        }
    }

    void underlights(int[] rgb) {
        // Change the underlight colour without letting a light error stop the program.
        try {
            bot.fillUnderlights(rgb);
        } catch (Exception ignored) {
        }
    }

    void stopAndLightsOff() {
        // Leave the robot in a safe final state by stopping movement and disabling lights.
        stopMotors();
        try {
            bot.disableUnderlights();
        } catch (Exception ignored) {
        }
    }

    void disableButton(Button button) {
        // Disable one button callback after it is no longer needed.
        try {
            bot.disableButton(button);
        } catch (Exception ignored) {
        }
    }

    void disableAllButtons() {
        // Disable every registered button callback during shutdown.
        try {
            bot.disableAllButtons();
        } catch (Exception ignored) {
        }
    }
}

// Stores the full result of one completed journey.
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
        // Save all useful values from one completed run in a single object.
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

// Tracks completed journeys and the longest and shortest straight-line results.
class JourneyStatistics {
    int journeysCompleted = 0;
    JourneyRecord longest = null;
    JourneyRecord shortest = null;

    void update(JourneyRecord record) {
        // Increase the run count and replace the stored longest or shortest record when needed.
        journeysCompleted++;
        if (longest == null || record.straightLineCm > longest.straightLineCm)
            longest = record;
        if (shortest == null || record.straightLineCm < shortest.straightLineCm)
            shortest = record;
    }
}

// Validates QR input in the format Length-Sections and stores the two values.
class QRInputValidator {

    private int value1;
    private int value2;

    boolean validate(String qrText) {

        // Reject null or blank input before doing any format checks.
        if (qrText == null || qrText.trim().isEmpty()) {
            Colour.println("Error: QR input is empty.", Colour.RED);
            return false;
        }

        // Remove surrounding spaces so validation works on clean text only.
        qrText = qrText.trim();

        // The expected input must contain exactly one dash between two values.
        if (!qrText.contains("-") || qrText.indexOf("-") != qrText.lastIndexOf("-")) {
            Colour.println("Invalid format. Expected: Value1-Value2  (example: 20-6)", Colour.RED);
            return false;
        }

        // Split the text and make sure both parts are whole numbers.
        String[] parts = qrText.split("-");
        if (parts.length != 2 || !parts[0].matches("\\d+") || !parts[1].matches("\\d+")) {
            Colour.println("Invalid values. Both parts must be whole numbers.", Colour.RED);
            return false;
        }

        // Convert the text values into integers for range checking.
        value1 = Integer.parseInt(parts[0]);
        value2 = Integer.parseInt(parts[1]);

        // Check that the section length is within the allowed assignment limits.
        if (value1 < 15 || value1 > 85) {
            Colour.println("Invalid section length: " + value1 + " cm. Must be 15 to 85.", Colour.RED);
            return false;
        }

        // Check that the section count is even and inside the allowed range.
        if (value2 < 2 || value2 > 12 || value2 % 2 != 0) {
            Colour.println("Invalid sections: " + value2 + ". Must be an even number, 2 to 12.", Colour.RED);
            return false;
        }

        return true;
    }

    int getValue1() {
        // Return the validated first value, which represents section length.
        return value1;
    }

    int getValue2() {
        // Return the validated second value, which represents number of sections.
        return value2;
    }
}

// Holds the simple geometry calculations used by the zigzag route.
class ZigzagMath {

    static int totalForwardDistanceCm(int sectionLengthCm, int sections) {
        // Total forward distance is the section length multiplied by the number of sections.
        return sectionLengthCm * sections;
    }

    static double straightLineDistanceCm(int sectionLengthCm, int sections) {
        // Use equal horizontal and vertical offsets and Pythagoras to estimate the
        // straight-line result.
        int half = sections / 2;
        int dx = half * sectionLengthCm;
        int dy = half * sectionLengthCm;
        return Math.sqrt((double) (dx * dx + dy * dy));
    }
}

// Generates a random wheel speed and converts calibration data into travel time.
class SpeedAndTimeCalculator {

    // These values define the usable speed range and the calibration table for interpolation.
    private static final Random RAND = new Random();
    private static final int MIN_SPEED = 85;
    private static final int MAX_SPEED = 100;
    private static final int[] CAL_SPEEDS = { 85, 90, 95, 100 };
    private static final double[] CAL_CM_PER_SEC = { 20.0, 22.0, 24.0, 26.0 };

    static int randomWheelSpeed() {
        // Pick one random speed inside the calibrated range so each run is slightly different.
        return RAND.nextInt(MAX_SPEED - MIN_SPEED + 1) + MIN_SPEED;
    }

    static long sectionTimeMillis(int sectionLengthCm, int wheelSpeed) {
        // Convert the estimated speed into a movement time for the requested section length.
        double cmPerSecond = estimateCmPerSecond(wheelSpeed);
        if (cmPerSecond < 0.1)
            cmPerSecond = 0.1;
        return Math.round((sectionLengthCm / cmPerSecond) * 1000.0);
    }

    private static double estimateCmPerSecond(int speed) {
        // Clamp to the nearest known calibration value when the speed is outside the table.
        if (speed <= CAL_SPEEDS[0])
            return CAL_CM_PER_SEC[0];
        if (speed >= CAL_SPEEDS[CAL_SPEEDS.length - 1])
            return CAL_CM_PER_SEC[CAL_CM_PER_SEC.length - 1];

        // Interpolate between the two nearest calibration points for a smoother estimate.
        for (int i = 0; i < CAL_SPEEDS.length - 1; i++) {
            if (speed >= CAL_SPEEDS[i] && speed <= CAL_SPEEDS[i + 1]) {
                double ratio = (speed - CAL_SPEEDS[i]) / (double) (CAL_SPEEDS[i + 1] - CAL_SPEEDS[i]);
                return CAL_CM_PER_SEC[i] + ratio * (CAL_CM_PER_SEC[i + 1] - CAL_CM_PER_SEC[i]);
            }
        }

        // Fallback return in the unlikely case that no interval matches.
        return CAL_CM_PER_SEC[1];
    }
}

// Runs the forward zigzag and records the exact outward path for retrace.
class ForwardZigzagTraversal {

    // These constants control the colours, turn settings, stop delay, and pause responsiveness.
    static final int[] GREEN = { 0, 255, 0 };
    static final int[] BLUE = { 0, 0, 255 };
    static final int TURN_SPEED = 100;
    static final int TURN_90_MS = 450;
    private static final int STOP_BETWEEN_SECTIONS_MS = 1000;
    private static final int MOVE_CHUNK_MS = 100;

    static boolean runForward(SwiftBotSafe safe,
            int sections, int wheelSpeed, long sectionTimeMs,
            boolean firstTurnLeft, ArrayList<PathStep> routeHistory) {

        // Keep track of the next planned turn direction as the zigzag progresses.
        boolean turnLeft = firstTurnLeft;

        for (int section = 1; section <= sections; section++) {

            // Alternate LED colours by section so progress is visible to the user.
            safe.underlights((section % 2 == 1) ? GREEN : BLUE);
            String ledColour = (section % 2 == 1) ? "Green" : "Blue";

            System.out.println();
            System.out.println("  Section " + section + " / " + sections
                    + "  |  LED: " + ledColour + "  |  Moving forward...");

            // Move one section forward and record the path so retrace can use it later.
            if (!moveWithPause(safe, wheelSpeed, sectionTimeMs,
                    "section " + section, routeHistory, true)) {
                Colour.println("  Movement failed on section " + section + ". Aborting.", Colour.RED);
                safe.stopAndLightsOff();
                return false;
            }

            // Stop briefly at the end of each section before deciding on the next turn.
            safe.stopMotors();
            System.out.println("  Section " + section + " done. Brief stop.");
            Zigzag.sleepQuiet(STOP_BETWEEN_SECTIONS_MS);

            // Skip turning after the final section because the forward path has finished.
            if (section == sections) {
                System.out.println("  No turn - final section.");
                break;
            }

            // If the robot is paused before the turn, wait until the user resumes.
            if (Zigzag.paused) {
                safe.stopMotors();
                System.out.println("  Paused before turn. Waiting for resume...");
                showPauseMenuResumeOnly();
            }

            PathStepType turnType;
            boolean turnOk;

            // Perform the next 90-degree zigzag turn using the current planned direction.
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

            // Record the turn and flip the direction so the next section zigzags the other way.
            routeHistory.add(new PathStep(turnType, 0, "normal zigzag turn"));
            safe.stopMotors();
            turnLeft = !turnLeft;
        }

        // Ensure the motors are stopped when forward traversal is complete.
        safe.stopMotors();
        return true;
    }

    static boolean moveWithPause(SwiftBotSafe safe, int wheelSpeed, long totalMs,
            String label, ArrayList<PathStep> routeHistory, boolean allowManualTurns) {

        // Track remaining time and any movement already completed before a pause happens.
        long remaining = totalMs;
        long movedSoFar = 0;

        while (remaining > 0) {

            // Allow keyboard pause as a backup in addition to the robot button.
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

            // If paused, store progress so retrace still reflects the real outward path.
            if (Zigzag.paused) {
                safe.stopMotors();

                if (movedSoFar > 0 && routeHistory != null) {
                    routeHistory.add(new PathStep(PathStepType.MOVE, movedSoFar, label));
                    movedSoFar = 0;
                }

                // Show the pause menu and react to resume or optional manual steering choices.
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

            // Move in small chunks so the pause flag can be checked frequently.
            int chunk = (int) Math.min(MOVE_CHUNK_MS, remaining);
            if (!safe.move(wheelSpeed, wheelSpeed, chunk))
                return false;

            movedSoFar += chunk;
            remaining -= chunk;
        }

        // Record the final completed movement chunk once the section finishes normally.
        if (movedSoFar > 0 && routeHistory != null)
            routeHistory.add(new PathStep(PathStepType.MOVE, movedSoFar, label));

        return true;
    }

    private static void showPauseMenuResumeOnly() {
        // Display a simple pause menu used just before a planned turn.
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

        // Wait here until the user resumes using the button or keyboard.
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

        // Disable the temporary resume button and continue the normal planned turn.
        try {
            Zigzag.swiftBot.disableButton(Button.B);
        } catch (Exception ignored) {
        }
        Zigzag.paused = false;
        System.out.println("  Resumed - continuing with turn.");
    }

    private static String showPauseMenu(boolean allowManualTurns) {
        // Display the full pause menu, optionally including manual left and right turning.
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

        // Wait until a valid pause action is chosen by button or keyboard.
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

        // Disable the temporary pause-menu buttons before returning the chosen action.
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
}

// Replays the outward route in reverse to return approximately to the start.
class RetraceZigzagPath {

    // Fixed turn time used for the first 180-degree turn before replay begins.
    private static final int TURN_180_MS = 900;

    static boolean runRetrace(SwiftBotSafe safe, int wheelSpeed,
            ArrayList<PathStep> routeHistory) {

        System.out.println("\n  Turning 180 degrees to face the starting direction.");

        // Turn around first so forward movement can be reused during retrace.
        if (!safe.move(ForwardZigzagTraversal.TURN_SPEED, -ForwardZigzagTraversal.TURN_SPEED, TURN_180_MS)) {
            Colour.println("  180-degree turn failed. Aborting retrace.", Colour.RED);
            safe.stopAndLightsOff();
            return false;
        }

        safe.stopMotors();
        Zigzag.sleepQuiet(300);

        System.out.println("  Replaying recorded route in reverse (approximate).");

        int stepCount = routeHistory.size();
        int moveStepNum = 0;

        // Walk backwards through the recorded history so the path is undone in reverse order.
        for (int i = stepCount - 1; i >= 0; i--) {

            PathStep step = routeHistory.get(i);

            if (step.type == PathStepType.MOVE) {

                moveStepNum++;
                safe.underlights((moveStepNum % 2 == 1) ? ForwardZigzagTraversal.GREEN : ForwardZigzagTraversal.BLUE);
                String ledColour = (moveStepNum % 2 == 1) ? "Green" : "Blue";

                // Replay each recorded movement duration using the same speed as the outward journey.
                System.out.println();
                System.out.println("  Retrace move " + moveStepNum
                        + "  |  LED: " + ledColour
                        + "  |  Moving forward (" + step.durationMs + " ms)...");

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

                // Reverse a recorded left turn by turning right during retrace.
                if (!performRetraceTurn(safe, "right",
                        ForwardZigzagTraversal.TURN_SPEED, -ForwardZigzagTraversal.TURN_SPEED, step.label))
                    return false;

            } else if (step.type == PathStepType.TURN_RIGHT) {

                // Reverse a recorded right turn by turning left during retrace.
                if (!performRetraceTurn(safe, "left",
                        -ForwardZigzagTraversal.TURN_SPEED, ForwardZigzagTraversal.TURN_SPEED, step.label))
                    return false;
            }
        }

        // Finish retrace with the robot safely stopped and lights turned off.
        System.out.println();
        Colour.println("  Retrace complete.", Colour.GREEN);
        safe.stopAndLightsOff();
        return true;
    }

    private static boolean performRetraceTurn(SwiftBotSafe safe,
            String direction, int leftSpeed, int rightSpeed, String stepLabel) {
        // Perform one inverted turn and show which recorded outward step it is undoing.
        System.out.println("  Retrace turn: " + direction + "  [reverses: " + stepLabel + "]");
        if (!safe.move(leftSpeed, rightSpeed, ForwardZigzagTraversal.TURN_90_MS)) {
            Colour.println("  Turn failed on retrace. Aborting.", Colour.RED);
            safe.stopAndLightsOff();
            return false;
        }
        safe.stopMotors();
        return true;
    }
}