INSERT INTO books (id, title, topic, quantity, price)
VALUES
    (1, 'How to get a good grade in DOS in 40 minutes a day.', 'distributed systems', 10, 40),
    (2, 'RPCs for Noobs.', 'distributed systems', 5, 50),
    (3, 'Xen and the Art of Surviving Undergraduate School.', 'undergraduate school', 7, 45),
    (4, 'Cooking for the Impatient Undergrad.', 'undergraduate school', 8, 35),
    (5, 'How to finish Project 3 on time', 'distributed systems', 6, 45),
    (6, 'Why theory classes are so hard.', 'undergraduate school', 7, 40),
    (7, 'Spring in the Pioneer Valley', 'undergraduate school', 8, 35)
ON CONFLICT(id) DO NOTHING;
