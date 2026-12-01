ALTER TABLE order_item_lines
    ADD COLUMN cart_line_revision varchar(40)
    CHECK (cart_line_revision ~ '^[a-f0-9]{40}$');
