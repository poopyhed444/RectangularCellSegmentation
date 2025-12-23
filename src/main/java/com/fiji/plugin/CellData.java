package com.fiji.plugin;

import java.awt.Polygon;
import java.util.ArrayList;
import java.util.List;

/**
 * Data structure to store all measurements for a single cell in a single frame.
 */
public class CellData {
    private int frame;
    private int cellId;
    private int label;  // Label for this cell in this frame
    
    // Morphological measurements
    private double length;
    private double area;
    
    // Position data
    private double centerX;
    private double centerY;
    private double frontX;
    private double frontY;
    private double backX;
    private double backY;
    
    // Fluorescence intensity measurements
    private double meanIntensity;
    private double firstHalfIntensity;
    private double secondHalfIntensity;
    
    // Contour/boundary
    private Polygon boundary;
    
    // Track history
    private List<CellData> trackHistory;
    
    public CellData(int frame, int cellId) {
        this.frame = frame;
        this.cellId = cellId;
        this.trackHistory = new ArrayList<>();
    }
    
    // Getters and setters
    public int getFrame() { return frame; }
    public void setFrame(int frame) { this.frame = frame; }
    
    public int getCellId() { return cellId; }
    public void setCellId(int cellId) { this.cellId = cellId; }
    
    public int getLabel() { return label; }
    public void setLabel(int label) { this.label = label; }
    
    public double getLength() { return length; }
    public void setLength(double length) { this.length = length; }
    
    public double getArea() { return area; }
    public void setArea(double area) { this.area = area; }
    
    public double getCenterX() { return centerX; }
    public void setCenterX(double centerX) { this.centerX = centerX; }
    
    public double getCenterY() { return centerY; }
    public void setCenterY(double centerY) { this.centerY = centerY; }
    
    public double getFrontX() { return frontX; }
    public void setFrontX(double frontX) { this.frontX = frontX; }
    
    public double getFrontY() { return frontY; }
    public void setFrontY(double frontY) { this.frontY = frontY; }
    
    public double getBackX() { return backX; }
    public void setBackX(double backX) { this.backX = backX; }
    
    public double getBackY() { return backY; }
    public void setBackY(double backY) { this.backY = backY; }
    
    public double getMeanIntensity() { return meanIntensity; }
    public void setMeanIntensity(double meanIntensity) { this.meanIntensity = meanIntensity; }
    
    public double getFirstHalfIntensity() { return firstHalfIntensity; }
    public void setFirstHalfIntensity(double firstHalfIntensity) { this.firstHalfIntensity = firstHalfIntensity; }
    
    public double getSecondHalfIntensity() { return secondHalfIntensity; }
    public void setSecondHalfIntensity(double secondHalfIntensity) { this.secondHalfIntensity = secondHalfIntensity; }
    
    public Polygon getBoundary() { return boundary; }
    public void setBoundary(Polygon boundary) { this.boundary = boundary; }
    
    public List<CellData> getTrackHistory() { return trackHistory; }
    public void addToTrackHistory(CellData data) { this.trackHistory.add(data); }
    
    @Override
    public String toString() {
        return String.format("Cell %d (Frame %d): Area=%.2f, Length=%.2f, Center=(%.2f,%.2f)", 
                            cellId, frame, area, length, centerX, centerY);
    }
}
