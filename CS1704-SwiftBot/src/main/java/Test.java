import swiftbot.*;

/**
 * CelebrationTest
 * ---------------
 * Standalone test that runs the "celebration dive" movement pattern.
 * Run this file directly to check the movement without any other logic.
 */
public class Test {

    static SwiftBotAPI bot;

    public static void main(String[] args) throws InterruptedException {

        // Initialise SwiftBot
        try {
            bot = SwiftBotAPI.INSTANCE;
        } catch (Exception e) {
            System.out.println("I2C disabled! Could not connect to SwiftBot.");
            System.exit(5);
        }

        System.out.println("Starting test...");
        celebrationDive();
        System.out.println("Test finished.");
    }

    // -----------------------------------------------------------
    // Celebration dive — matches the movement in Formative_Task_2
    // -----------------------------------------------------------

    private static void celebrationDive() throws InterruptedException {
        System.out.println("Test dive!");

        blinkLEDsRandomOrder();

        bot.move(100, 100, 1000); // curve forward
        bot.move(0, 0, 3000); // spin / arc
        bot.move(90, 90, 1000); // curve forward
        bot.move(0, 0, 3000); // spin / arc
        bot.move(80, 80, 1000); // curve forward again
        bot.move(0, 0, 3000); // spin / arc
        bot.move(70, 70, 1000); // curve forward again
        bot.move(0, 0, 3000); // spin / arc
        bot.move(60, 60, 1000); // curve forward again

        blinkLEDsRandomOrder();

        // Stop and lights off
        bot.move(0, 0, 1);
        bot.disableUnderlights();

        System.out.println("Test complete!");
    }

    // -----------------------------------------------------------
    // LED blink helper — cycles through a few colours randomly
    // -----------------------------------------------------------

    private static void blinkLEDsRandomOrder() throws InterruptedException {
        int[][] colours = {
                { 255, 0, 0 }, // red
                { 0, 255, 0 }, // green
                { 0, 0, 255 }, // blue
                { 255, 255, 0 }, // yellow
                { 255, 0, 255 }, // magenta
                { 0, 255, 255 }, // cyan
        };

        java.util.List<int[]> list = new java.util.ArrayList<>(java.util.Arrays.asList(colours));
        java.util.Collections.shuffle(list);

        for (int[] rgb : list) {
            try {
                bot.fillUnderlights(rgb);
            } catch (Exception ignored) {
            }
            Thread.sleep(150);
        }

        try {
            bot.disableUnderlights();
        } catch (Exception ignored) {
        }
    }
}
