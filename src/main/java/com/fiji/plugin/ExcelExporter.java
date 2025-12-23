package com.fiji.plugin;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Exports cell tracking data to CSV format.
 */
public class ExcelExporter {
    
    private static final String[] HEADERS = {
        "Frame",
        "Cell ID", 
        "Length (pixels)",
        "Area (pixels²)",
        "Mean Intensity (entire cell)",
        "Mean Intensity (first half)",
        "Mean Intensity (second half)",
        "Center X",
        "Center Y",
        "Front X",
        "Front Y",
        "Back X",
        "Back Y"
    };
    
    /**
     * Export all cell tracks to a SINGLE CSV file with all cells combined.
     * Data is sorted by Cell ID, then by Frame.
     * 
     * @param cellTracks Map of cell ID to list of CellData across frames
     * @param outputPath Path for saving the CSV file
     * @throws IOException If file writing fails
     */
    public static void exportToExcel(Map<Integer, List<CellData>> cellTracks, String outputPath) throws IOException {
        // Ensure .csv extension
        if (!outputPath.toLowerCase().endsWith(".csv")) {
            outputPath = outputPath + ".csv";
        }
        
        // Collect all cell data and sort by Cell ID, then Frame
        List<CellData> allData = new ArrayList<>();
        for (List<CellData> track : cellTracks.values()) {
            allData.addAll(track);
        }
        
        // Sort by Cell ID first, then by Frame
        Collections.sort(allData, Comparator
            .comparingInt(CellData::getCellId)
            .thenComparingInt(CellData::getFrame));
        
        try (PrintWriter writer = new PrintWriter(new FileWriter(outputPath))) {
            // Write header row
            for (int i = 0; i < HEADERS.length; i++) {
                if (i > 0) writer.print(",");
                writer.print("\"" + HEADERS[i] + "\"");
            }
            writer.println();
            
            // Write all data
            for (CellData cellData : allData) {
                writer.print(cellData.getFrame());
                writer.print(",");
                writer.print(cellData.getCellId());
                writer.print(",");
                writer.print(cellData.getLength());
                writer.print(",");
                writer.print(cellData.getArea());
                writer.print(",");
                writer.print(cellData.getMeanIntensity());
                writer.print(",");
                writer.print(cellData.getFirstHalfIntensity());
                writer.print(",");
                writer.print(cellData.getSecondHalfIntensity());
                writer.print(",");
                writer.print(cellData.getCenterX());
                writer.print(",");
                writer.print(cellData.getCenterY());
                writer.print(",");
                writer.print(cellData.getFrontX());
                writer.print(",");
                writer.print(cellData.getFrontY());
                writer.print(",");
                writer.print(cellData.getBackX());
                writer.print(",");
                writer.print(cellData.getBackY());
                writer.println();
            }
        }
    }
    
    /**
     * Create a summary CSV file with statistics for all cells.
     * 
     * @param cellTracks Map of cell ID to list of CellData
     * @param summaryPath Path for the summary CSV file
     * @throws IOException If file writing fails
     */
    public static void exportSummaryToCSV(Map<Integer, List<CellData>> cellTracks, String summaryPath) throws IOException {
        try (PrintWriter writer = new PrintWriter(new FileWriter(summaryPath))) {
            // Write headers
            writer.println("\"Cell ID\",\"Total Frames\",\"Avg Length\",\"Avg Area\",\"Avg Intensity\"");
            
            // Sort by cell ID
            List<Integer> sortedIds = new ArrayList<>(cellTracks.keySet());
            Collections.sort(sortedIds);
            
            for (Integer cellId : sortedIds) {
                List<CellData> track = cellTracks.get(cellId);
                if (track.isEmpty()) continue;
                
                // Calculate averages
                double avgLength = track.stream().mapToDouble(CellData::getLength).average().orElse(0);
                double avgArea = track.stream().mapToDouble(CellData::getArea).average().orElse(0);
                double avgIntensity = track.stream().mapToDouble(CellData::getMeanIntensity).average().orElse(0);
                
                writer.print(cellId);
                writer.print(",");
                writer.print(track.size());
                writer.print(",");
                writer.printf("%.2f", avgLength);
                writer.print(",");
                writer.printf("%.2f", avgArea);
                writer.print(",");
                writer.printf("%.2f", avgIntensity);
                writer.println();
            }
        }
    }
}
