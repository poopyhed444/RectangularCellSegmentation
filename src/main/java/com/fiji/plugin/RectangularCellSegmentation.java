package com.fiji.plugin;

import ij.*;
import ij.gui.*;
import ij.plugin.PlugIn;
import ij.plugin.filter.ParticleAnalyzer;
import ij.plugin.filter.GaussianBlur;
import ij.plugin.frame.RoiManager;
import ij.process.*;
import ij.process.AutoThresholder;
import ij.measure.*;

import java.awt.*;
import java.awt.Polygon;
import java.io.File;
import java.util.*;
import java.util.List;

/**
 * Rectangular Cell Segmentation Plugin
 * 
 * Detects green fluorescent cells ONLY within microfluidic channels.
 * Channels are detected as the regions between dark horizontal lines.
 */
public class RectangularCellSegmentation implements PlugIn {
    
    private ImagePlus inputImage;
    private CellTracker tracker;
    private Map<Integer, List<CellData>> allCellTracks;
    private ImagePlus outputVideo;
    
    // Segmentation parameters
    private double minCellArea = 20.0;       // Minimum cell area in pixels
    private double maxCellArea = 50000.0;    // Maximum cell area in pixels
    private boolean createAnnotatedVideo = true;
    private boolean exportToExcel = true;
    
    // Channel detection
    private boolean filterByChannels = false;  // Only detect cells inside channels
    private int channelDarkThreshold = 80;    // Pixels darker than this are channel walls
    private ByteProcessor channelMask = null; // Mask of valid channel regions
    
    // Green detection - TrackMate-like approach using LOCAL CONTRAST
    private int localRadius = 20;             // Radius for local background estimation
    private int localContrastThreshold = 45;  // How much brighter than local background
    private int minGreenValue = 75;           // Absolute minimum green value
    private int greenDominance = 15;          // How much G must exceed R and B (lower = detect dimmer cells)
    
    // Morphological parameters
    private int closingIterations = 8;        // More aggressive closing
    private int horizontalGap = 100;           // Bridge larger gaps between cell parts
    private boolean useWatershed = false;

    // ROI/intensity options
    private boolean rectangularizeCellRoi = false;   // Optionally replace contour with bounding rectangle
    private int roiExtensionPixels = 2;               // Expand rectangle to grab faint edges
    
    // Processing ROI
    private Roi processingRoi = null;
    
    // Tracking parameters (TrackMate-like)
    private double maxTrackingDistance = 80.0;  // Max distance for frame-to-frame linking
    private int maxFrameGap = 5;                // Max frames a cell can be missing

    // Auto-rotation to straighten channel lines
    private boolean enableAutoRotate = true;
    private double autoRotateMaxAngle = 10.0;   // +/- degrees to search
    private double autoRotateStep = 0.5;        // degrees step
    
    @Override
    public void run(String arg) {
        inputImage = IJ.getImage();
        
        if (inputImage == null) {
            IJ.error("No image open", "Please open an AVI video first.");
            return;
        }
        
        if (inputImage.getStackSize() < 2) {
            IJ.error("Not a video", "Please open an AVI video (image stack).");
            return;
        }
        
        IJ.log("=== Cell Segmentation Started ===");
        IJ.log("Video: " + inputImage.getTitle());
        IJ.log("Dimensions: " + inputImage.getWidth() + "x" + inputImage.getHeight() + 
               ", Frames: " + inputImage.getStackSize());
        
        // Optional: auto-rotate so channels are horizontal (before ROI selection)
        configureAutoRotate();
        if (enableAutoRotate) {
            double angle = estimateRotationAngle(inputImage.getProcessor());
            if (Math.abs(angle) >= 0.1) {
                IJ.log(String.format("Auto-rotate: applying %.2f degrees", angle));
                String origTitle = inputImage.getTitle();
                rotateStack(inputImage, angle); // in-place, no duplicate stack
                inputImage.setTitle(origTitle);
                inputImage.updateAndDraw();
                IJ.selectWindow(inputImage.getTitle());
            } else {
                IJ.log("Auto-rotate: no meaningful rotation needed (angle < 0.1 deg)");
            }
        }

        // Step 1: Select processing region
        if (!selectProcessingRegion()) {
            return;
        }
        
        // Step 2: Detect channels and calibrate
        if (!calibrateDetection()) {
            return;
        }
        
        // Step 3: Show final parameters
        if (!showFinalDialog()) {
            return;
        }
        
        // Initialize tracker with TrackMate-like parameters
        tracker = new CellTracker(maxTrackingDistance);
        tracker.setGapClosingParameters(maxFrameGap, maxTrackingDistance * 2);
        allCellTracks = new HashMap<>();
        
        // Ensure ROI manager exists
        RoiManager roiManager = RoiManager.getInstance();
        if (roiManager == null) {
            roiManager = new RoiManager();
        }
        roiManager.reset();
        
        // Process video
        processVideo();
        
        // Export results
        if (exportToExcel) {
            exportResults();
        }
        
        IJ.log("=== Segmentation Complete ===");
        IJ.showMessage("Complete", "Cell segmentation and tracking finished!\n" +
                      "Total cells tracked: " + tracker.getTotalCellCount());
    }
    
    /**
     * Let user select the processing region.
     */
    private boolean selectProcessingRegion() {
        inputImage.deleteRoi();
        
        GenericDialog regionDialog = new GenericDialog("Step 1: Select Processing Region");
        regionDialog.addMessage("Select the region containing the microfluidic channels.\n\n" +
                               "Click 'Select Region' to draw a rectangle,\n" +
                               "or 'Process Entire Frame' to use the whole image.");
        regionDialog.enableYesNoCancel("Select Region", "Process Entire Frame");
        regionDialog.showDialog();
        
        if (regionDialog.wasCanceled()) {
            return false;
        }
        
        if (regionDialog.wasOKed()) {
            IJ.setTool("rect");
            new WaitForUserDialog("Select Processing Region", 
                "Draw a rectangle around the channels to analyze,\nthen click OK.").show();
            processingRoi = inputImage.getRoi();
            
            if (processingRoi != null) {
                IJ.log("Processing ROI: " + processingRoi.getBounds());
            }
        }
        
        return true;
    }
    
    /**
     * Calibrate detection with live preview.
     */
    private boolean calibrateDetection() {
        ImageProcessor ip = inputImage.getProcessor();
        
        // Get working region - ONLY process inside the ROI
        ImageProcessor workIP;
        if (processingRoi != null) {
            ip.setRoi(processingRoi);
            workIP = ip.crop();  // This crops to ONLY the selected region
            IJ.log("Working on cropped region: " + workIP.getWidth() + "x" + workIP.getHeight());
        } else {
            workIP = ip.duplicate();
        }
        
        // Auto-detect optimal parameters using Otsu
        autoDetectParameters(workIP);
        
        // Show the cropped original (what we're actually analyzing)
        ImagePlus originalImg = new ImagePlus("Cropped Region (analyzing this only)", workIP.duplicate());
        originalImg.show();
        
        // Detect channels and create mask
        channelMask = detectChannels(workIP);
        ImagePlus channelImg = new ImagePlus("Channel Mask (black = inside channels)", channelMask.duplicate());
        channelImg.show();
        
        // Detect green cells
        ByteProcessor cellMask = detectGreenCells(workIP);
        
        // Apply channel filter
        if (filterByChannels && channelMask != null) {
            applyChannelMask(cellMask, channelMask);
        }
        
        ImagePlus cellImg = new ImagePlus("Detected Cells (white = cells)", cellMask);
        cellImg.show();
        
        // Store reference for auto-detect button
        final ImageProcessor finalWorkIP = workIP;
        
        // Parameter dialog
        GenericDialog gd = new GenericDialog("Step 2: Calibrate Detection");
        gd.addMessage("Parameters auto-detected using Otsu on LOCAL CONTRAST.\n" +
                     "(Detects cells brighter than surroundings, not whole channels.)\n" +
                     "Adjust if needed. WHITE = detected cells.");
        
        gd.addMessage("\n=== Channel Detection ===");
        gd.addCheckbox("Only detect cells inside channels", filterByChannels);
        gd.addNumericField("Channel wall darkness threshold:", channelDarkThreshold, 0);
        
        gd.addMessage("\n=== Green Cell Detection (Otsu Local Contrast) ===");
        gd.addNumericField("Local radius (pixels):", localRadius, 0);
        gd.addNumericField("Local contrast threshold:", localContrastThreshold, 0);
        gd.addNumericField("Minimum green value:", minGreenValue, 0);
        gd.addNumericField("Green dominance (lower=dimmer cells):", greenDominance, 0);
        
        gd.addMessage("\n=== Cell Connectivity ===");
        gd.addNumericField("Horizontal gap to bridge (pixels):", horizontalGap, 0);
        gd.addNumericField("Closing iterations:", closingIterations, 0);
        gd.addCheckbox("Use watershed (separate touching)", useWatershed);

        gd.addMessage("\n=== ROI Options ===");
        gd.addCheckbox("Rectangularize cell ROIs (fill bounding box)", rectangularizeCellRoi);
        gd.addNumericField("ROI extension (pixels):", roiExtensionPixels, 0);
        
        gd.addDialogListener((gd2, e) -> {
            filterByChannels = gd2.getNextBoolean();
            channelDarkThreshold = (int) gd2.getNextNumber();
            localRadius = (int) gd2.getNextNumber();
            localContrastThreshold = (int) gd2.getNextNumber();
            minGreenValue = (int) gd2.getNextNumber();
            greenDominance = (int) gd2.getNextNumber();
            horizontalGap = (int) gd2.getNextNumber();
            closingIterations = (int) gd2.getNextNumber();
            useWatershed = gd2.getNextBoolean();
            rectangularizeCellRoi = gd2.getNextBoolean();
            roiExtensionPixels = (int) gd2.getNextNumber();
            
            // Update channel mask
            channelMask = detectChannels(finalWorkIP);
            channelImg.setProcessor(channelMask.duplicate());
            channelImg.updateAndDraw();
            
            // Update cell detection
            ByteProcessor newCellMask = detectGreenCells(finalWorkIP);
            if (filterByChannels && channelMask != null) {
                applyChannelMask(newCellMask, channelMask);
            }
            cellImg.setProcessor(newCellMask);
            cellImg.updateAndDraw();
            
            return true;
        });
        
        gd.showDialog();
        
        originalImg.close();
        channelImg.close();
        cellImg.close();
        
        return !gd.wasCanceled();
    }
    
    /**
     * Auto-detect optimal parameters using AGGRESSIVE Otsu thresholding.
     * Uses higher multipliers to detect only bright fluorescent cells,
     * not channel edges or dim regions.
     */
    private void autoDetectParameters(ImageProcessor ip) {
        int width = ip.getWidth();
        int height = ip.getHeight();
        
        // Extract RGB channels
        ByteProcessor greenProc = new ByteProcessor(width, height);
        ByteProcessor redProc = new ByteProcessor(width, height);
        ByteProcessor blueProc = new ByteProcessor(width, height);
        
        if (ip instanceof ColorProcessor) {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = ip.get(x, y);
                    int r = (pixel >> 16) & 0xff;
                    int g = (pixel >> 8) & 0xff;
                    int b = pixel & 0xff;
                    redProc.set(x, y, r);
                    greenProc.set(x, y, g);
                    blueProc.set(x, y, b);
                }
            }
        } else {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int v = ip.get(x, y) & 0xff;
                    greenProc.set(x, y, v);
                    redProc.set(x, y, v);
                    blueProc.set(x, y, v);
                }
            }
        }
        
        // Calculate statistics
        ImageStatistics rawStats = greenProc.getStatistics();
        double rawMean = rawStats.mean;
        double rawStdDev = rawStats.stdDev;
        
        // Estimate cell size from preliminary threshold
        int prelimThreshold = (int)(rawMean + rawStdDev);
        ByteProcessor prelimMask = (ByteProcessor) greenProc.duplicate();
        prelimMask.threshold(prelimThreshold);
        int[] cellDimensions = estimateCellDimensions(prelimMask);
        int estimatedCellWidth = cellDimensions[0];
        int estimatedCellHeight = cellDimensions[1];
        
        // Set localRadius - should be comparable to cell size for good local background
        localRadius = Math.max(15, Math.min(40, Math.max(estimatedCellWidth, estimatedCellHeight) / 2));
        
        // Create LOCAL CONTRAST image
        ByteProcessor blurred = (ByteProcessor) greenProc.duplicate();
        ImagePlus blurImg = new ImagePlus("blur", blurred);
        IJ.run(blurImg, "Gaussian Blur...", "sigma=" + localRadius);
        blurred = (ByteProcessor) blurImg.getProcessor();
        
        // Calculate contrast image and find Otsu threshold
        ByteProcessor contrastImg = new ByteProcessor(width, height);
        int maxContrast = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int original = greenProc.get(x, y) & 0xff;
                int background = blurred.get(x, y) & 0xff;
                int contrast = Math.max(0, original - background);
                contrastImg.set(x, y, contrast);
                if (contrast > maxContrast) maxContrast = contrast;
            }
        }
        
        int[] contrastHistogram = contrastImg.getHistogram();
        AutoThresholder thresholder = new AutoThresholder();
        int otsuContrastThreshold = thresholder.getThreshold(AutoThresholder.Method.Otsu, contrastHistogram);
        
        // VERY AGGRESSIVE: multiply Otsu threshold by 3.0 to be highly selective
        // This ensures we only get truly bright fluorescent regions, not channel edges
        double aggressiveMultiplier = 3.0;
        localContrastThreshold = Math.max(40, (int)(otsuContrastThreshold * aggressiveMultiplier));
        
        // Cap at reasonable value (don't exceed 80% of max contrast)
        localContrastThreshold = Math.min(localContrastThreshold, (int)(maxContrast * 0.8));
        
        // For minGreenValue: find the 55th percentile of green channel
        // This is a moderate threshold - not too strict
        int[] greenHistogram = greenProc.getHistogram();
        int totalPixels = width * height;
        int cumulativeCount = 0;
        int percentile55Value = 60;
        for (int i = 0; i < 256; i++) {
            cumulativeCount += greenHistogram[i];
            if (cumulativeCount >= totalPixels * 0.55) {
                percentile55Value = i;
                break;
            }
        }
        
        // Use 55th percentile as minimum - lower than before but still filters dark pixels
        minGreenValue = Math.max(40, Math.min(80, percentile55Value));
        
        // Set horizontalGap and closingIterations based on cell size
        // Use larger gap to connect elongated cells that may have dim middle sections
        horizontalGap = Math.max(40, Math.min(100, estimatedCellWidth));
        closingIterations = Math.max(6, Math.min(12, estimatedCellHeight / 2));
        
        // Log auto-detected values
        IJ.log("=== Auto-Detection (AGGRESSIVE Otsu) ===");
        IJ.log("Image mean: " + String.format("%.1f", rawMean) + ", stdDev: " + String.format("%.1f", rawStdDev));
        IJ.log("Raw Otsu on contrast: " + otsuContrastThreshold + " -> Aggressive (x" + aggressiveMultiplier + "): " + localContrastThreshold);
        IJ.log("Green 55th percentile: " + percentile55Value);
        IJ.log("Estimated cell size: " + estimatedCellWidth + " x " + estimatedCellHeight + " pixels");
        IJ.log("Auto-detected parameters:");
        IJ.log("  localRadius: " + localRadius);
        IJ.log("  localContrastThreshold: " + localContrastThreshold);
        IJ.log("  minGreenValue: " + minGreenValue);
        IJ.log("  horizontalGap: " + horizontalGap);
        IJ.log("  closingIterations: " + closingIterations);
    }
    
    /**
     * Estimate typical cell dimensions from a binary mask.
     * Returns [width, height] of typical bright regions.
     */
    private int[] estimateCellDimensions(ByteProcessor binaryMask) {
        int width = binaryMask.getWidth();
        int height = binaryMask.getHeight();
        
        // Measure run lengths horizontally (cell widths)
        java.util.List<Integer> horizontalRuns = new java.util.ArrayList<>();
        for (int y = 0; y < height; y++) {
            int runLength = 0;
            for (int x = 0; x < width; x++) {
                if (binaryMask.get(x, y) == 255) {
                    runLength++;
                } else {
                    if (runLength > 5) {  // Ignore tiny specs
                        horizontalRuns.add(runLength);
                    }
                    runLength = 0;
                }
            }
            if (runLength > 5) {
                horizontalRuns.add(runLength);
            }
        }
        
        // Measure run lengths vertically (cell heights)
        java.util.List<Integer> verticalRuns = new java.util.ArrayList<>();
        for (int x = 0; x < width; x++) {
            int runLength = 0;
            for (int y = 0; y < height; y++) {
                if (binaryMask.get(x, y) == 255) {
                    runLength++;
                } else {
                    if (runLength > 3) {  // Ignore tiny specs
                        verticalRuns.add(runLength);
                    }
                    runLength = 0;
                }
            }
            if (runLength > 3) {
                verticalRuns.add(runLength);
            }
        }
        
        // Calculate median run lengths
        int medianWidth = calculateMedian(horizontalRuns);
        int medianHeight = calculateMedian(verticalRuns);
        
        // Default values if no runs found
        if (medianWidth == 0) medianWidth = 40;
        if (medianHeight == 0) medianHeight = 15;
        
        return new int[]{medianWidth, medianHeight};
    }
    
    /**
     * Calculate median of a list of integers.
     */
    private int calculateMedian(java.util.List<Integer> values) {
        if (values.isEmpty()) return 0;
        
        java.util.Collections.sort(values);
        int size = values.size();
        if (size % 2 == 0) {
            return (values.get(size/2 - 1) + values.get(size/2)) / 2;
        } else {
            return values.get(size/2);
        }
    }
    
    /**
     * Detect channel regions (horizontal bright bands separated by dark walls) using a periodic spacing prior.
     * Assumes roughly uniform spacing between channels. Returns a mask where channels are BLACK (0) and background white.
     */
    private ByteProcessor detectChannels(ImageProcessor ip) {
        int width = ip.getWidth();
        int height = ip.getHeight();

        // Grayscale luminance
        ByteProcessor gray;
        if (ip instanceof ColorProcessor) {
            gray = new ByteProcessor(width, height);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = ip.get(x, y);
                    int r = (pixel >> 16) & 0xff;
                    int g = (pixel >> 8) & 0xff;
                    int b = pixel & 0xff;
                    int lum = (int)(0.299 * r + 0.587 * g + 0.114 * b);
                    gray.set(x, y, lum);
                }
            }
        } else {
            gray = (ByteProcessor) ip.duplicate();
        }

        // Row-wise projection (mean luminance per row)
        double[] rowMean = new double[height];
        for (int y = 0; y < height; y++) {
            double sum = 0;
            for (int x = 0; x < width; x++) {
                sum += gray.get(x, y) & 0xff;
            }
            rowMean[y] = sum / width;
        }

        // Smooth profile
        double[] smooth = new double[height];
        int win = 7; // odd
        int half = win / 2;
        for (int y = 0; y < height; y++) {
            double sum = 0;
            int count = 0;
            for (int k = -half; k <= half; k++) {
                int yy = y + k;
                if (yy >= 0 && yy < height) {
                    sum += rowMean[yy];
                    count++;
                }
            }
            smooth[y] = sum / Math.max(1, count);
        }

        // Normalize: subtract median to remove global offset
        double med = medianDouble(smooth);
        for (int i = 0; i < smooth.length; i++) smooth[i] -= med;

        // Estimate pitch via autocorrelation in plausible range
        int minPitch = Math.max(12, height / 80);    // small channels lower bound
        int maxPitch = Math.max(minPitch + 10, height / 6); // upper bound heuristic
        int bestLag = minPitch;
        double bestCorr = -1e9;
        for (int lag = minPitch; lag <= maxPitch; lag++) {
            double num = 0, d1 = 0, d2 = 0;
            for (int i = 0; i + lag < smooth.length; i++) {
                double a = smooth[i];
                double b = smooth[i + lag];
                num += a * b;
                d1 += a * a;
                d2 += b * b;
            }
            double denom = Math.sqrt(Math.max(1e-9, d1 * d2));
            double corr = (denom > 0) ? num / denom : -1e9;
            if (corr > bestCorr) {
                bestCorr = corr;
                bestLag = lag;
            }
        }

        int pitch = Math.max(minPitch, Math.min(maxPitch, bestLag));
        int bandHalf = Math.max(5, (int)(pitch * 0.35));

        // Align channels by finding best offset within one pitch
        int bestOffset = 0;
        double bestOffsetScore = -1e9;
        for (int offset = 0; offset < pitch; offset++) {
            double score = 0;
            for (int y = offset; y < height; y += pitch) {
                score += smooth[y];
            }
            if (score > bestOffsetScore) {
                bestOffsetScore = score;
                bestOffset = offset;
            }
        }

        java.util.List<Integer> centers = new ArrayList<>();
        for (int y = bestOffset; y < height; y += pitch) {
            centers.add(y);
        }

        // Build mask: start white, paint channels black around centers
        ByteProcessor mask = new ByteProcessor(width, height);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) mask.set(x, y, 255);
        }
        for (int c : centers) {
            int y0 = Math.max(0, c - bandHalf);
            int y1 = Math.min(height - 1, c + bandHalf);
            for (int yy = y0; yy <= y1; yy++) {
                for (int x = 0; x < width; x++) {
                    mask.set(x, yy, 0);
                }
            }
        }

        return mask;
    }

    // Robust statistics helpers for channel detection
    private double medianDouble(double[] values) {
        double[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        int n = copy.length;
        if (n == 0) return 0.0;
        return (n % 2 == 0) ? (copy[n/2 - 1] + copy[n/2]) / 2.0 : copy[n/2];
    }

    private double mad(double[] values, double median) {
        double[] dev = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            dev[i] = Math.abs(values[i] - median);
        }
        return medianDouble(dev);
    }
    
    /**
     * Detect green fluorescent cells using LOCAL CONTRAST detection.
     * This is similar to TrackMate - finds pixels brighter than their local neighborhood.
     * IMPORTANT: Also requires pixels to be actually GREEN (not just bright).
     */
    private ByteProcessor detectGreenCells(ImageProcessor ip) {
        int width = ip.getWidth();
        int height = ip.getHeight();
        
        // Extract RGB channels
        ByteProcessor greenProc = new ByteProcessor(width, height);
        ByteProcessor redProc = new ByteProcessor(width, height);
        ByteProcessor blueProc = new ByteProcessor(width, height);
        
        if (ip instanceof ColorProcessor) {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = ip.get(x, y);
                    int r = (pixel >> 16) & 0xff;
                    int g = (pixel >> 8) & 0xff;
                    int b = pixel & 0xff;
                    redProc.set(x, y, r);
                    greenProc.set(x, y, g);
                    blueProc.set(x, y, b);
                }
            }
        } else {
            // Grayscale - just use as green channel
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int v = ip.get(x, y) & 0xff;
                    greenProc.set(x, y, v);
                    redProc.set(x, y, v);
                    blueProc.set(x, y, v);
                }
            }
        }
        
        // Create a blurred version for local background estimation
        ByteProcessor blurredGreen = (ByteProcessor) greenProc.duplicate();
        ImagePlus blurImg = new ImagePlus("blur", blurredGreen);
        IJ.run(blurImg, "Gaussian Blur...", "sigma=" + localRadius);
        blurredGreen = (ByteProcessor) blurImg.getProcessor();
        
        // Detect pixels that are:
        // 1. Locally bright in green channel (brighter than local background)
        // 2. Actually GREEN - green channel is higher than red and blue
        ByteProcessor mask = new ByteProcessor(width, height);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int g = greenProc.get(x, y) & 0xff;
                int r = redProc.get(x, y) & 0xff;
                int b = blueProc.get(x, y) & 0xff;
                int localBackground = blurredGreen.get(x, y) & 0xff;
                
                // Check if pixel is locally bright in green
                boolean isLocallyBright = (g >= minGreenValue) && 
                                         (g > localBackground + localContrastThreshold);
                
                // Check if pixel is actually GREEN (not gray/white)
                // greenDominance controls how strict: lower value = detect dimmer cells
                // For WHITE pixels: R, G, B are all high and similar - we must REJECT these
                // For GREEN fluorescence: G should be clearly dominant
                
                // Method 1: Green must be higher than both red and blue by greenDominance amount
                boolean isActuallyGreen = (g > r + greenDominance) && (g > b + greenDominance);
                
                // Method 2: Green must be proportionally dominant (ratio check)
                // Ratio threshold scales with greenDominance: 15->1.15, 10->1.10, 5->1.05
                int maxOther = Math.max(r, b);
                double ratioThreshold = 1.0 + (greenDominance / 100.0);
                boolean isProportionallyGreen = (maxOther > 0) && 
                                                ((double)g / maxOther > ratioThreshold) &&
                                                (g > r) && (g > b);
                
                // Method 3: For very bright green, be a bit stricter
                boolean isBrightGreen = (g > 140) && (g > r + greenDominance + 5) && (g > b + greenDominance + 5);
                
                // Must pass local brightness AND one of the green checks
                boolean isCell = isLocallyBright && (isActuallyGreen || isProportionallyGreen || isBrightGreen);
                
                mask.set(x, y, isCell ? 255 : 0);
            }
        }
        
        // Bridge horizontal gaps - do multiple passes to connect longer chains
        bridgeHorizontalGaps(mask, horizontalGap);
        bridgeHorizontalGaps(mask, horizontalGap);  // Second pass catches newly connected regions
        
        // Morphological closing
        ImagePlus tempImg = new ImagePlus("temp", mask);
        for (int i = 0; i < closingIterations; i++) {
            IJ.run(tempImg, "Dilate", "");
        }
        for (int i = 0; i < closingIterations; i++) {
            IJ.run(tempImg, "Erode", "");
        }
        
        // Fill holes
        IJ.run(tempImg, "Fill Holes", "");
        
        // Optional watershed
        if (useWatershed) {
            IJ.run(tempImg, "Watershed", "");
        }
        
        return (ByteProcessor) tempImg.getProcessor();
    }
    
    /**
     * Apply channel mask - remove detections outside channels.
     */
    private void applyChannelMask(ByteProcessor cellMask, ByteProcessor channelMask) {
        int width = cellMask.getWidth();
        int height = cellMask.getHeight();
        
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                // Channel mask is BLACK (0) inside channels; WHITE outside
                if ((channelMask.get(x, y) & 0xff) != 0) { // outside channel
                    cellMask.set(x, y, 0);
                }
            }
        }
    }
    
    /**
     * Bridge horizontal gaps between bright regions.
     */
    private void bridgeHorizontalGaps(ByteProcessor binary, int maxGap) {
        int width = binary.getWidth();
        int height = binary.getHeight();
        
        for (int y = 0; y < height; y++) {
            int lastWhiteX = -1;
            
            for (int x = 0; x < width; x++) {
                if (binary.get(x, y) == 255) {
                    if (lastWhiteX >= 0 && (x - lastWhiteX) <= maxGap) {
                        for (int fillX = lastWhiteX + 1; fillX < x; fillX++) {
                            binary.set(fillX, y, 255);
                        }
                    }
                    lastWhiteX = x;
                }
            }
        }
        
        // Vertical bridging with smaller gap
        int verticalGap = Math.max(3, maxGap / 4);
        for (int x = 0; x < width; x++) {
            int lastWhiteY = -1;
            
            for (int y = 0; y < height; y++) {
                if (binary.get(x, y) == 255) {
                    if (lastWhiteY >= 0 && (y - lastWhiteY) <= verticalGap) {
                        for (int fillY = lastWhiteY + 1; fillY < y; fillY++) {
                            binary.set(x, fillY, 255);
                        }
                    }
                    lastWhiteY = y;
                }
            }
        }
    }
    
    /**
     * Final parameter dialog.
     */
    private boolean showFinalDialog() {
        GenericDialog gd = new GenericDialog("Step 3: Cell Size, Tracking & Output");
        
        gd.addMessage("=== Cell Size Filters ===");
        gd.addNumericField("Min cell area (pixels):", minCellArea, 0);
        gd.addNumericField("Max cell area (pixels):", maxCellArea, 0);
        
        gd.addMessage("\n=== Tracking (TrackMate-like) ===");
        gd.addNumericField("Max linking distance (pixels):", maxTrackingDistance, 0);
        gd.addNumericField("Max frame gap (gap closing):", maxFrameGap, 0);
        
        gd.addMessage("\n=== Output Options ===");
        gd.addCheckbox("Create annotated video", createAnnotatedVideo);
        gd.addCheckbox("Export to CSV", exportToExcel);
        
        gd.showDialog();
        
        if (gd.wasCanceled()) {
            return false;
        }
        
        minCellArea = gd.getNextNumber();
        maxCellArea = gd.getNextNumber();
        maxTrackingDistance = gd.getNextNumber();
        maxFrameGap = (int) gd.getNextNumber();
        createAnnotatedVideo = gd.getNextBoolean();
        exportToExcel = gd.getNextBoolean();
        
        return true;
    }

    /**
     * Configure auto-rotation parameters before processing.
     */
    private void configureAutoRotate() {
        GenericDialog gd = new GenericDialog("Auto-Rotate Channels");
        gd.addCheckbox("Auto-rotate to straighten channel lines", enableAutoRotate);
        gd.addNumericField("Search max angle (deg)", autoRotateMaxAngle, 1);
        gd.addNumericField("Search step (deg)", autoRotateStep, 1);
        gd.showDialog();
        if (gd.wasCanceled()) {
            return; // keep previous settings
        }
        enableAutoRotate = gd.getNextBoolean();
        autoRotateMaxAngle = Math.max(1.0, gd.getNextNumber());
        autoRotateStep = Math.max(0.1, gd.getNextNumber());
    }

    /**
     * Estimate rotation angle using Sobel-detected dominant line orientation (channels).
     */
    private double estimateRotationAngle(ImageProcessor ip) {
        return estimateAngleSobel(ip);
    }

    /**
     * Coarse angle from Sobel edge orientations (dominant line angle).
     */
    private double estimateAngleSobel(ImageProcessor ip) {
        ImageProcessor gray = ip.duplicate().convertToByte(true);

        int w = gray.getWidth();
        int h = gray.getHeight();

        int[][] kx = {{-1, 0, 1}, {-2, 0, 2}, {-1, 0, 1}};
        int[][] ky = {{-1, -2, -1}, {0, 0, 0}, {1, 2, 1}};

        double[] mag = new double[w * h];
        double[] ang = new double[w * h];

        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                double gx = 0, gy = 0;
                for (int j = -1; j <= 1; j++) {
                    for (int i = -1; i <= 1; i++) {
                        int v = gray.get(x + i, y + j) & 0xff;
                        gx += kx[j + 1][i + 1] * v;
                        gy += ky[j + 1][i + 1] * v;
                    }
                }
                double gmag = Math.hypot(gx, gy);
                double theta = Math.toDegrees(Math.atan2(gy, gx));
                double lineAngle = theta + 90.0;
                while (lineAngle >= 90) lineAngle -= 180;
                while (lineAngle < -90) lineAngle += 180;
                int idx = y * w + x;
                mag[idx] = gmag;
                ang[idx] = lineAngle;
            }
        }

        double[] magCopy = Arrays.copyOf(mag, mag.length);
        Arrays.sort(magCopy);
        double magThresh = magCopy[(int) (magCopy.length * 0.9)];

        int bins = 181;
        double[] hist = new double[bins];
        for (int i = 0; i < mag.length; i++) {
            if (mag[i] < magThresh) continue;
            double a = ang[i];
            int bin = (int) Math.round(a + 90);
            if (bin >= 0 && bin < bins) {
                hist[bin] += mag[i];
            }
        }

        int bestBin = 90;
        double bestVal = -1;
        for (int b = 0; b < bins; b++) {
            if (hist[b] > bestVal) {
                bestVal = hist[b];
                bestBin = b;
            }
        }
        double dominantAngle = bestBin - 90.0;
        double angle = -dominantAngle;
        double maxAbs = Math.max(1.0, autoRotateMaxAngle);
        angle = Math.max(-maxAbs, Math.min(maxAbs, angle));
        IJ.log(String.format("Auto-rotate coarse (Sobel): dominant line=%.2f deg, apply=%.2f deg", dominantAngle, angle));
        return angle;
    }

    /**
     * Row-contrast score: stddev of row means (higher when channels are horizontal).
     */
    private double rowContrastScore(ImageProcessor ip) {
        int width = ip.getWidth();
        int height = ip.getHeight();
        double[] rowMean = new double[height];
        for (int y = 0; y < height; y++) {
            double sum = 0;
            for (int x = 0; x < width; x++) {
                sum += ip.get(x, y) & 0xff;
            }
            rowMean[y] = sum / width;
        }
        double mean = 0;
        for (double v : rowMean) mean += v;
        mean /= height;
        double var = 0;
        for (double v : rowMean) {
            double d = v - mean;
            var += d * d;
        }
        var /= Math.max(1, height - 1);
        return Math.sqrt(var);
    }

    /**
     * Rotate the entire stack by a given angle.
     */
    private ImagePlus rotateStack(ImagePlus src, double angle) {
        ImageStack in = src.getStack();
        int w = in.getWidth();
        int h = in.getHeight();
        ImageStack out = new ImageStack(w, h);
        for (int i = 1; i <= in.getSize(); i++) {
            ImageProcessor p = in.getProcessor(i).duplicate();
            p.setInterpolationMethod(ImageProcessor.BILINEAR);
            p.rotate(angle);
            out.addSlice(p);
        }
        src.setStack(out);
        return src;
    }
    
    /**
     * Process entire video frame by frame.
     */
    private void processVideo() {
        int nFrames = inputImage.getStackSize();
        ImageStack inputStack = inputImage.getStack();
        
        int outWidth = inputImage.getWidth();
        int outHeight = inputImage.getHeight();
        
        ImageStack outputStack = null;
        if (createAnnotatedVideo) {
            outputStack = new ImageStack(outWidth, outHeight);
        }
        
        IJ.showProgress(0, nFrames);
        
        for (int frame = 1; frame <= nFrames; frame++) {
            IJ.showProgress(frame, nFrames);
            
            if (frame % 20 == 1 || frame == nFrames) {
                IJ.log("Processing frame " + frame + "/" + nFrames);
            }
            
            ImageProcessor ip = inputStack.getProcessor(frame).duplicate();
            
            List<CellData> frameCells = detectCells(ip, frame);
            
            frameCells = tracker.trackCells(frameCells, frame);
            
            for (CellData cell : frameCells) {
                int cellId = cell.getCellId();
                if (!allCellTracks.containsKey(cellId)) {
                    allCellTracks.put(cellId, new ArrayList<>());
                }
                allCellTracks.get(cellId).add(cell);
            }
            
            if (createAnnotatedVideo && outputStack != null) {
                ImageProcessor annotatedFrame = createAnnotatedFrame(
                    inputStack.getProcessor(frame).duplicate(), frameCells);
                outputStack.addSlice("Frame_" + frame, annotatedFrame);
            }
            
            if (frame % 20 == 1 || frame == nFrames) {
                IJ.log("  Detected " + frameCells.size() + " cells");
            }
        }
        
        if (createAnnotatedVideo && outputStack != null) {
            outputVideo = new ImagePlus(inputImage.getTitle() + "_Annotated", outputStack);
            outputVideo.show();
        }
        
        IJ.showProgress(1.0);
    }
    
    /**
     * Detect cells in a single frame.
     */
    private List<CellData> detectCells(ImageProcessor ip, int frameNumber) {
        List<CellData> cells = new ArrayList<>();
        
        ImageProcessor workIP;
        int offsetX = 0;
        int offsetY = 0;
        
        if (processingRoi != null) {
            ip.setRoi(processingRoi);
            workIP = ip.crop();
            offsetX = processingRoi.getBounds().x;
            offsetY = processingRoi.getBounds().y;
        } else {
            workIP = ip.duplicate();
        }
        
        // Detect green cells
        ByteProcessor cellMask = detectGreenCells(workIP);
        
        // Apply channel filter if enabled
        if (filterByChannels) {
            ByteProcessor framechannelMask = detectChannels(workIP);
            applyChannelMask(cellMask, framechannelMask);
        }
        
        // Analyze particles
        ImagePlus maskImg = new ImagePlus("mask", cellMask);
        
        RoiManager roiManager = RoiManager.getInstance();
        if (roiManager == null) {
            roiManager = new RoiManager();
        }
        roiManager.reset();
        
        int options = ParticleAnalyzer.ADD_TO_MANAGER;
        int measurements = Measurements.AREA | Measurements.CENTROID | 
                          Measurements.SHAPE_DESCRIPTORS | Measurements.RECT;
        ResultsTable rt = new ResultsTable();
        
        ParticleAnalyzer pa = new ParticleAnalyzer(options, measurements, rt, 
                                                    minCellArea, maxCellArea, 0.0, 1.0);
        pa.analyze(maskImg);
        
        if (roiManager.getCount() == 0) {
            return cells;
        }
        
        Roi[] rois = roiManager.getRoisAsArray();
        
        // Extract green channel for measurements
        ImageProcessor greenChannel = extractGreenChannel(workIP);
        
        // Measure each detected cell
        for (int i = 0; i < rois.length; i++) {
            CellData cellData = measureCell(workIP, greenChannel, rois[i], frameNumber, i, offsetX, offsetY);
            if (cellData != null) {
                cells.add(cellData);
            }
        }
        
        roiManager.reset();
        
        return cells;
    }
    
    /**
     * Extract green channel from image.
     */
    private ImageProcessor extractGreenChannel(ImageProcessor ip) {
        int width = ip.getWidth();
        int height = ip.getHeight();
        
        ByteProcessor greenProc = new ByteProcessor(width, height);
        
        if (ip instanceof ColorProcessor) {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = ip.get(x, y);
                    int green = (pixel >> 8) & 0xff;
                    greenProc.set(x, y, green);
                }
            }
        } else {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    greenProc.set(x, y, ip.get(x, y) & 0xff);
                }
            }
        }
        
        return greenProc;
    }
    
    /**
     * Measure all parameters for a single cell.
     */
    private CellData measureCell(ImageProcessor originalIP, ImageProcessor greenChannel, 
                                  Roi cellRoi, int frame, int tempId, int offsetX, int offsetY) {
        CellData cell = new CellData(frame, tempId);

        // Optionally replace contour with an expanded bounding rectangle to capture full cell extent
        if (rectangularizeCellRoi) {
            cellRoi = toRectangularRoi(cellRoi, greenChannel, roiExtensionPixels);
        }
        
        greenChannel.setRoi(cellRoi);
        ImageStatistics stats = ImageStatistics.getStatistics(greenChannel, 
                                Measurements.AREA + Measurements.MEAN + 
                                Measurements.CENTER_OF_MASS + Measurements.CENTROID +
                                Measurements.SHAPE_DESCRIPTORS, null);
        
        cell.setArea(stats.area);
        cell.setMeanIntensity(stats.mean);
        
        Rectangle bounds = cellRoi.getBounds();
        double length = Math.max(bounds.width, bounds.height);
        cell.setLength(length);
        
        cell.setCenterX(stats.xCentroid + offsetX);
        cell.setCenterY(stats.yCentroid + offsetY);
        
        calculateFrontBackPositions(cell, cellRoi, offsetX, offsetY);
        calculateHalfIntensities(cell, greenChannel, cellRoi);
        
        // Store boundary
        Polygon boundary = cellRoi.getPolygon();
        if (boundary != null) {
            Polygon adjustedBoundary = new Polygon();
            for (int i = 0; i < boundary.npoints; i++) {
                adjustedBoundary.addPoint(boundary.xpoints[i] + offsetX, 
                                          boundary.ypoints[i] + offsetY);
            }
            cell.setBoundary(adjustedBoundary);
        } else {
            Polygon poly = new Polygon();
            poly.addPoint(bounds.x + offsetX, bounds.y + offsetY);
            poly.addPoint(bounds.x + bounds.width + offsetX, bounds.y + offsetY);
            poly.addPoint(bounds.x + bounds.width + offsetX, bounds.y + bounds.height + offsetY);
            poly.addPoint(bounds.x + offsetX, bounds.y + bounds.height + offsetY);
            cell.setBoundary(poly);
        }
        
        return cell;
    }

    /**
     * Replace the ROI with an expanded bounding rectangle to avoid uneven contours.
     */
    private Roi toRectangularRoi(Roi roi, ImageProcessor ip, int extension) {
        Rectangle bounds = roi.getBounds();
        int x = Math.max(0, bounds.x - extension);
        int y = Math.max(0, bounds.y - extension);
        int w = Math.min(ip.getWidth() - x, bounds.width + 2 * extension);
        int h = Math.min(ip.getHeight() - y, bounds.height + 2 * extension);
        return new Roi(x, y, Math.max(1, w), Math.max(1, h));
    }
    
    /**
     * Calculate front and back positions.
     */
    private void calculateFrontBackPositions(CellData cell, Roi cellRoi, int offsetX, int offsetY) {
        Rectangle bounds = cellRoi.getBounds();
        boolean horizontal = bounds.width >= bounds.height;
        
        if (horizontal) {
            cell.setFrontX(bounds.x + offsetX);
            cell.setFrontY(bounds.y + bounds.height / 2.0 + offsetY);
            cell.setBackX(bounds.x + bounds.width + offsetX);
            cell.setBackY(bounds.y + bounds.height / 2.0 + offsetY);
        } else {
            cell.setFrontX(bounds.x + bounds.width / 2.0 + offsetX);
            cell.setFrontY(bounds.y + offsetY);
            cell.setBackX(bounds.x + bounds.width / 2.0 + offsetX);
            cell.setBackY(bounds.y + bounds.height + offsetY);
        }
    }
    
    /**
     * Calculate half intensities.
     */
    private void calculateHalfIntensities(CellData cell, ImageProcessor ip, Roi cellRoi) {
        Rectangle bounds = cellRoi.getBounds();
        
        if (bounds.width < 2 || bounds.height < 2) {
            cell.setFirstHalfIntensity(cell.getMeanIntensity());
            cell.setSecondHalfIntensity(cell.getMeanIntensity());
            return;
        }
        
        boolean horizontal = bounds.width >= bounds.height;
        ShapeRoi cellShape = new ShapeRoi(cellRoi);
        
        try {
            if (horizontal) {
                int halfWidth = Math.max(1, bounds.width / 2);

                // Intersect half-rectangles with the cell shape so background pixels are excluded
                ShapeRoi firstHalf = new ShapeRoi(new Roi(bounds.x, bounds.y, halfWidth, bounds.height));
                ShapeRoi firstMask = firstHalf.and(cellShape);
                ip.setRoi(firstMask);
                ImageStatistics stats1 = ImageStatistics.getStatistics(ip, Measurements.MEAN + Measurements.AREA, null);
                double count1 = stats1.pixelCount;
                double sum1 = stats1.mean * count1;
                cell.setFirstHalfIntensity(stats1.mean);
                
                ShapeRoi secondHalf = new ShapeRoi(new Roi(bounds.x + halfWidth, bounds.y, 
                                                           bounds.width - halfWidth, bounds.height));
                ShapeRoi secondMask = secondHalf.and(cellShape);
                ip.setRoi(secondMask);
                ImageStatistics stats2 = ImageStatistics.getStatistics(ip, Measurements.MEAN + Measurements.AREA, null);
                double count2 = stats2.pixelCount;
                double sum2 = stats2.mean * count2;
                cell.setSecondHalfIntensity(stats2.mean);

                // Optional consistency check (not stored): recombinedMean = (sum1 + sum2) / (count1 + count2)
            } else {
                int halfHeight = Math.max(1, bounds.height / 2);
                
                ShapeRoi firstHalf = new ShapeRoi(new Roi(bounds.x, bounds.y, bounds.width, halfHeight));
                ShapeRoi firstMask = firstHalf.and(cellShape);
                ip.setRoi(firstMask);
                ImageStatistics stats1 = ImageStatistics.getStatistics(ip, Measurements.MEAN + Measurements.AREA, null);
                double count1 = stats1.pixelCount;
                double sum1 = stats1.mean * count1;
                cell.setFirstHalfIntensity(stats1.mean);
                
                ShapeRoi secondHalf = new ShapeRoi(new Roi(bounds.x, bounds.y + halfHeight, 
                                                           bounds.width, bounds.height - halfHeight));
                ShapeRoi secondMask = secondHalf.and(cellShape);
                ip.setRoi(secondMask);
                ImageStatistics stats2 = ImageStatistics.getStatistics(ip, Measurements.MEAN + Measurements.AREA, null);
                double count2 = stats2.pixelCount;
                double sum2 = stats2.mean * count2;
                cell.setSecondHalfIntensity(stats2.mean);

                // Optional consistency check: recombinedMean = (sum1 + sum2) / (count1 + count2)
            }
        } catch (Exception e) {
            cell.setFirstHalfIntensity(cell.getMeanIntensity());
            cell.setSecondHalfIntensity(cell.getMeanIntensity());
        }
    }
    
    /**
     * Create annotated frame.
     */
    private ImageProcessor createAnnotatedFrame(ImageProcessor original, List<CellData> cells) {
        ImageProcessor annotated;
        if (original instanceof ColorProcessor) {
            annotated = original.duplicate();
        } else {
            annotated = original.convertToRGB();
        }
        
        // Draw processing ROI
        if (processingRoi != null) {
            annotated.setColor(Color.CYAN);
            annotated.setLineWidth(2);
            annotated.draw(processingRoi);
        }
        
        // Use larger font for better visibility
        Font font = new Font("SansSerif", Font.BOLD, 14);
        annotated.setFont(font);
        
        for (CellData cell : cells) {
            Polygon boundary = cell.getBoundary();
            
            if (boundary != null && boundary.npoints > 0) {
                // Yellow boundary with thicker line
                annotated.setColor(Color.YELLOW);
                annotated.setLineWidth(2);
                annotated.drawPolygon(boundary);
                
                // Cell ID label
                String cellLabel = "Cell " + cell.getCellId();
                int labelX = (int) cell.getCenterX() - 20;
                int labelY = (int) cell.getCenterY() - 10;
                
                // Black outline for visibility
                annotated.setColor(Color.BLACK);
                annotated.drawString(cellLabel, labelX-1, labelY);
                annotated.drawString(cellLabel, labelX+1, labelY);
                annotated.drawString(cellLabel, labelX, labelY-1);
                annotated.drawString(cellLabel, labelX, labelY+1);
                
                // White text
                annotated.setColor(Color.WHITE);
                annotated.drawString(cellLabel, labelX, labelY);
                
                // Center marker
                int cx = (int) cell.getCenterX();
                int cy = (int) cell.getCenterY();
                annotated.setColor(Color.MAGENTA);
                annotated.fillOval(cx - 3, cy - 3, 6, 6);
            }
        }
        
        return annotated;
    }
    
    /**
     * Export results to CSV files.
     */
    private void exportResults() {
        try {
            // Ask user where to save the CSV file
            ij.io.SaveDialog sd = new ij.io.SaveDialog("Save Cell Data as CSV", 
                inputImage.getTitle().replaceAll("\\.[^.]*$", "") + "_CellData", ".csv");
            
            if (sd.getFileName() == null) {
                IJ.log("Export cancelled by user");
                return;
            }
            
            String directory = sd.getDirectory();
            String fileName = sd.getFileName();
            
            String csvPath = directory + fileName;
            
            // Export all cells to a single CSV file
            ExcelExporter.exportToExcel(allCellTracks, csvPath);
            
            // Export summary CSV
            String summaryPath = csvPath.replaceAll("\\.csv$", "_Summary.csv");
            if (!summaryPath.endsWith("_Summary.csv")) {
                summaryPath = csvPath + "_Summary.csv";
            }
            ExcelExporter.exportSummaryToCSV(allCellTracks, summaryPath);
            
            IJ.log("CSV files exported:");
            IJ.log("  All cell data: " + csvPath);
            IJ.log("  Summary file: " + summaryPath);
            IJ.log("Total cells tracked: " + tracker.getTotalCellCount());
            
            for (Integer cellId : allCellTracks.keySet()) {
                List<CellData> track = allCellTracks.get(cellId);
                IJ.log("Cell " + cellId + ": tracked for " + track.size() + " frames");
            }
            
        } catch (Exception e) {
            IJ.error("Export Error", "Failed to export results: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
